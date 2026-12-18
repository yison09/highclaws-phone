#!/usr/bin/env python3
"""Measure an APK's size composition (stdlib only).

Usage:
    python3 scripts/measure-apk.py app.apk
    python3 scripts/measure-apk.py app-release.apk --dex --top 15
    python3 scripts/measure-apk.py app.apk --json > size.json

Reports, per APK:
  * total file size, compressed payload, central directory, and any
    unreferenced/padding bytes (zipflinger alignment padding, stale
    incremental-build holes, APK signing block, ...)
  * compressed and uncompressed sizes grouped by component
    (dex, lib/<abi>/*.so, res/font, res/drawable, ..., resources.arsc,
     kotlin/, META-INF/, assets/, other)
  * largest files
  * with --dex: per-dex header counts (strings, types, methods, classes)
    as a cheap proxy for how much code a dex holds.
"""

from __future__ import annotations

import argparse
import json
import os
import struct
import sys
import zipfile
from collections import defaultdict
from pathlib import Path

CATEGORY_ORDER = [
    "dex",
    "lib/*.so",
    "resources.arsc",
    "res/font",
    "res/drawable",
    "res/layout",
    "res/xml",
    "res/other",
    "AndroidManifest.xml",
    "kotlin/",
    "META-INF/",
    "assets/",
    "other",
]


def human(n: int) -> str:
    if n >= 1024 * 1024:
        return f"{n / (1024 * 1024):.2f} MB"
    if n >= 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n} B"


def category_of(name: str) -> str:
    if "/" not in name and name.endswith(".dex"):
        return "dex"
    if name.startswith("lib/") and name.endswith(".so"):
        return "lib/*.so"
    if name == "resources.arsc":
        return "resources.arsc"
    if name == "AndroidManifest.xml":
        return "AndroidManifest.xml"
    if name.startswith("res/font/"):
        return "res/font"
    if name.startswith("res/drawable"):
        return "res/drawable"
    if name.startswith("res/layout"):
        return "res/layout"
    if name.startswith("res/xml"):
        return "res/xml"
    if name.startswith("res/"):
        return "res/other"
    if name.startswith("kotlin/"):
        return "kotlin/"
    if name.startswith("META-INF/"):
        return "META-INF/"
    if name.startswith("assets/"):
        return "assets/"
    return "other"


def abi_of(name: str) -> str:
    if name.startswith("lib/"):
        parts = name.split("/")
        if len(parts) >= 3:
            return parts[1]
    return "?"


def dex_stats(data: bytes) -> dict:
    """Parse the fixed dex header (works for dex 035..041)."""
    if len(data) < 112 or not data.startswith(b"dex\n"):
        return {"error": "not a dex"}
    magic = data[4:7].decode("ascii", "replace")
    checksum = struct.unpack_from("<I", data, 8)[0]
    file_size, header_size, endian_tag = struct.unpack_from("<III", data, 32)
    (
        string_ids_size,
        string_ids_off,
        type_ids_size,
        type_ids_off,
        proto_ids_size,
        proto_ids_off,
        field_ids_size,
        field_ids_off,
        method_ids_size,
        method_ids_off,
        class_defs_size,
        class_defs_off,
    ) = struct.unpack_from("<12I", data, 56)
    return {
        "dex_version": magic,
        "file_size": file_size,
        "header_size": header_size,
        "endian_tag": endian_tag,
        "checksum": checksum,
        "strings": string_ids_size,
        "types": type_ids_size,
        "protos": proto_ids_size,
        "fields": field_ids_size,
        "methods": method_ids_size,
        "classes": class_defs_size,
        "class_defs_off": class_defs_off,
        "string_ids_off": string_ids_off,
        "method_ids_off": method_ids_off,
    }


def scan_padding(path: Path, infos: list[zipfile.ZipInfo]) -> dict:
    """Find bytes in the file not covered by any local entry or the CD."""
    file_size = path.stat().st_size
    ordered = sorted(infos, key=lambda i: i.header_offset)
    gaps = []
    prev_end = 0
    with open(path, "rb") as fh:
        for info in ordered:
            if info.header_offset < prev_end:
                # Overlapping local headers: malformed / unusual zip.
                continue
            if info.header_offset > prev_end:
                gaps.append(
                    {
                        "offset": prev_end,
                        "length": info.header_offset - prev_end,
                        "before": info.filename,
                    }
                )
            fh.seek(info.header_offset)
            hdr = fh.read(30)
            if len(hdr) < 30 or hdr[:4] != b"PK\x03\x04":
                prev_end = max(prev_end, info.header_offset)
                continue
            name_len, extra_len = struct.unpack_from("<HH", hdr, 26)
            end = info.header_offset + 30 + name_len + extra_len + info.compress_size
            prev_end = max(prev_end, end)
    # Central directory and EOCD: parse EOCD (last 22+ bytes, may have comment).
    cd_offset = cd_size = None
    with open(path, "rb") as fh:
        fh.seek(max(0, file_size - 65557))
        tail = fh.read()
        pos = tail.rfind(b"PK\x05\x06")
        if pos >= 0 and len(tail) - pos >= 22:
            cd_size, cd_offset = struct.unpack_from("<II", tail, pos + 12)
    tail_gap = 0
    if cd_offset is not None and cd_offset >= prev_end:
        tail_gap = cd_offset - prev_end
    return {
        "file_size": file_size,
        "gap_bytes_between_entries": sum(g["length"] for g in gaps),
        "gap_bytes_before_cd": tail_gap,
        "gaps": sorted(gaps, key=lambda g: -g["length"])[:10],
        "central_directory_offset": cd_offset,
        "central_directory_size": cd_size,
    }


def analyze(path: Path, top: int, with_dex: bool) -> dict:
    z = zipfile.ZipFile(path)
    infos = z.infolist()
    cats = defaultdict(lambda: {"compressed": 0, "uncompressed": 0, "count": 0})
    abis = defaultdict(lambda: {"compressed": 0, "uncompressed": 0, "files": []})
    files = []
    dex = {}
    for info in infos:
        name = info.filename
        if name.endswith("/"):
            continue
        cat = category_of(name)
        c = cats[cat]
        c["compressed"] += info.compress_size
        c["uncompressed"] += info.file_size
        c["count"] += 1
        files.append(
            {
                "name": name,
                "category": cat,
                "compressed": info.compress_size,
                "uncompressed": info.file_size,
                "method": info.compress_type,
                "offset": info.header_offset,
            }
        )
        if cat == "lib/*.so":
            a = abis[abi_of(name)]
            a["compressed"] += info.compress_size
            a["uncompressed"] += info.file_size
            a["files"].append(name)
        if with_dex and cat == "dex":
            try:
                dex[name] = dex_stats(z.read(name))
            except Exception as exc:  # corrupt / encrypted entry
                dex[name] = {"error": str(exc)}
    total_compressed = sum(f["compressed"] for f in files)
    total_uncompressed = sum(f["uncompressed"] for f in files)
    padding = scan_padding(path, infos)
    result = {
        "apk": str(path),
        "file_size": padding["file_size"],
        "entry_count": len(files),
        "payload_compressed": total_compressed,
        "payload_uncompressed": total_uncompressed,
        "zip_overhead_estimate": padding["file_size"] - total_compressed,
        "padding": padding,
        "categories": {},
        "abis": {k: v for k, v in sorted(abis.items())},
        "top_files": sorted(files, key=lambda f: -f["compressed"])[: max(0, top)],
        "dex": dex,
    }
    for cat in CATEGORY_ORDER:
        if cat in cats:
            c = cats[cat]
            result["categories"][cat] = {
                "compressed": c["compressed"],
                "uncompressed": c["uncompressed"],
                "count": c["count"],
                "pct_of_payload": round(100.0 * c["compressed"] / total_compressed, 2)
                if total_compressed
                else 0.0,
            }
    for cat, c in cats.items():
        if cat not in result["categories"]:
            result["categories"][cat] = {
                "compressed": c["compressed"],
                "uncompressed": c["uncompressed"],
                "count": c["count"],
                "pct_of_payload": round(100.0 * c["compressed"] / total_compressed, 2)
                if total_compressed
                else 0.0,
            }
    return result


def print_report(r: dict, top: int) -> None:
    fs = r["file_size"]
    print(f"== {r['apk']} ==")
    print(
        f"file size: {fs:,} B ({human(fs)})   entries: {r['entry_count']}   "
        f"payload(compressed): {r['payload_compressed']:,} B ({human(r['payload_compressed'])})"
    )
    p = r["padding"]
    gap_total = p["gap_bytes_between_entries"] + p["gap_bytes_before_cd"]
    if gap_total:
        print(
            f"! unreferenced/padding bytes: {gap_total:,} B ({human(gap_total)}, "
            f"{100.0 * gap_total / fs:.1f}% of file) — gaps between entries "
            f"{p['gap_bytes_between_entries']:,} B, before central dir {p['gap_bytes_before_cd']:,} B"
        )
        for g in p["gaps"][:3]:
            print(
                f"    gap {g['length']:,} B at offset {g['offset']:,} before {g['before']}"
            )
    print()
    print(f"{'component':<20} {'count':>5} {'compressed':>12} {'uncompressed':>13} {'%':>6}")
    print("-" * 62)
    for cat in CATEGORY_ORDER:
        if cat not in r["categories"]:
            continue
        c = r["categories"][cat]
        print(
            f"{cat:<20} {c['count']:>5} {human(c['compressed']):>12} "
            f"{human(c['uncompressed']):>13} {c['pct_of_payload']:>5.1f}%"
        )
    if r["abis"]:
        print()
        print("native libs by ABI:")
        for abi, a in r["abis"].items():
            print(
                f"  {abi:<14} {len(a['files'])} file(s)  {human(a['compressed'])} compressed  "
                f"{human(a['uncompressed'])} uncompressed"
            )
    if top:
        print()
        print(f"top {top} files (by compressed size):")
        for f in r["top_files"]:
            method = "stored" if f["method"] == 0 else "deflate"
            print(
                f"  {human(f['compressed']):>10} ({human(f['uncompressed']):>10}, {method:<7})  {f['name']}"
            )
    if r["dex"]:
        print()
        print("dex header stats (strings/types/methods/classes):")
        print(f"  {'dex':<14} {'size':>10} {'strings':>9} {'types':>7} {'methods':>9} {'classes':>9}")
        for name, d in sorted(r["dex"].items()):
            if "error" in d:
                print(f"  {name:<14} error: {d['error']}")
                continue
            print(
                f"  {name:<14} {human(d['file_size']):>10} {d['strings']:>9} "
                f"{d['types']:>7} {d['methods']:>9} {d['classes']:>9}"
            )
    print()


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("apk", nargs="+", help="APK file(s) to measure")
    ap.add_argument("--top", type=int, default=10, help="show N largest files (default 10)")
    ap.add_argument("--dex", action="store_true", help="parse dex headers for class/string counts")
    ap.add_argument("--json", action="store_true", help="emit JSON instead of a text report")
    args = ap.parse_args()
    results = []
    for p in args.apk:
        path = Path(p)
        if not path.is_file():
            print(f"not found: {path}", file=sys.stderr)
            return 2
        results.append(analyze(path, args.top, args.dex))
    if args.json:
        print(json.dumps(results if len(results) > 1 else results[0], indent=2, ensure_ascii=False))
    else:
        for r in results:
            print_report(r, args.top)
    return 0


if __name__ == "__main__":
    sys.exit(main())
