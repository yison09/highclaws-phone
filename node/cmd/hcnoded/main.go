// Command hcnoded is a Linux test harness: it runs the same hcnode package used
// by the Android AAR, with a local shell executor, so the tunnel + reverse SSH
// server and the WireGuard egress proxy can be verified without a phone.
//
//	hcnoded <endpoint> <password> [publicKeyFile]   run the node
//	hcnoded proxy-keygen                            print a client WireGuard keypair
//	hcnoded proxy-serve [config.json]               run the egress proxy (JSON on stdin if no file)
package main

import (
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"os/signal"
	"syscall"

	"hcnode"
)

type localExec struct{}

func (localExec) Exec(cmd string) *hcnode.ExecResult {
	out, err := exec.Command("/bin/sh", "-c", cmd).Output()
	code := 0
	if err != nil {
		if ee, ok := err.(*exec.ExitError); ok {
			code = ee.ExitCode()
			return &hcnode.ExecResult{Stdout: out, Stderr: string(ee.Stderr), ExitCode: code}
		}
		return &hcnode.ExecResult{Stderr: err.Error(), ExitCode: 1}
	}
	return &hcnode.ExecResult{Stdout: out, ExitCode: 0}
}

type logger struct{}

func (logger) OnStatus(state, detail string) {
	fmt.Fprintf(os.Stderr, "[status] %s %s\n", state, detail)
}

func main() {
	if len(os.Args) >= 2 && os.Args[1] == "proxy-keygen" {
		keys, err := hcnode.ProxyKeygen()
		if err != nil {
			fmt.Fprintln(os.Stderr, "keygen:", err)
			os.Exit(1)
		}
		fmt.Println(keys)
		return
	}
	if len(os.Args) >= 2 && os.Args[1] == "proxy-serve" {
		serveProxy(os.Args[2:])
		return
	}
	if len(os.Args) < 3 {
		fmt.Fprintln(os.Stderr, "usage: hcnoded <endpoint> <password> [publicKeyFile] | proxy-keygen | proxy-serve [config.json]")
		os.Exit(2)
	}
	cfg := &hcnode.Config{Endpoint: os.Args[1], Password: os.Args[2]}
	if len(os.Args) > 3 {
		b, err := os.ReadFile(os.Args[3])
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		cfg.PublicKey = string(b)
	}
	if err := hcnode.Start(cfg, localExec{}, logger{}); err != nil {
		fmt.Fprintln(os.Stderr, "start:", err)
		os.Exit(1)
	}
	fmt.Fprintln(os.Stderr, "hcnoded running, ctrl-c to stop")
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGINT, syscall.SIGTERM)
	<-ch
	hcnode.Stop()
}

// serveProxy runs the WireGuard egress proxy until interrupted, mirroring
// `hc-proxy serve` (JSON on stdin) with an optional file argument.
func serveProxy(args []string) {
	var cfg hcnode.ProxyConfig
	if len(args) > 0 {
		raw, err := os.ReadFile(args[0])
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		if err := json.Unmarshal(raw, &cfg); err != nil {
			fmt.Fprintln(os.Stderr, "read proxy config:", err)
			os.Exit(1)
		}
	} else if err := json.NewDecoder(os.Stdin).Decode(&cfg); err != nil {
		fmt.Fprintln(os.Stderr, "read proxy config:", err)
		os.Exit(1)
	}
	if err := hcnode.StartProxy(&cfg, logger{}); err != nil {
		fmt.Fprintln(os.Stderr, "start proxy:", err)
		os.Exit(1)
	}
	fmt.Fprintln(os.Stderr, "hcnoded proxy running, ctrl-c to stop")
	ch := make(chan os.Signal, 1)
	signal.Notify(ch, syscall.SIGINT, syscall.SIGTERM)
	<-ch
	hcnode.StopProxy()
}
