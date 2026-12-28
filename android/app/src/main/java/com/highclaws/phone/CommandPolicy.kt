package com.highclaws.phone

/**
 * Default-deny command policy for commands arriving from the sandbox over the
 * SSH tunnel. Unless the user turns on "Allow arbitrary shell", only a small
 * allowlist of screen-control / inspection commands is accepted, shell
 * operators are rejected and obviously destructive commands are blocked.
 *
 * The check runs in [Dispatcher] before any backend (Root / Shizuku /
 * Accessibility) sees the command, so it applies to every control tier.
 */
object CommandPolicy {
    enum class Reason {
        EMPTY, OPERATOR, DISALLOWED, DESTRUCTIVE, PROTECTED_PATH, SUBCOMMAND
    }

    data class Decision(val allowed: Boolean, val reason: Reason? = null, val detail: String = "")

    private val ALLOWED_HEADS = setOf(
        "input", "screencap", "uiautomator", "am", "pm", "dumpsys",
        "getprop", "settings", "wm", "ls", "cat", "pwd", "id", "echo", "date",
    )

    private val SHELL_OPERATORS = listOf(";", "|", "&", "`", "\$(", "\${", "\n", "\r", ">", "<")

    private val DESTRUCTIVE_PATTERNS = listOf(
        "rm ", "rm\t", "rmdir", "dd ", "dd\t", "mkfs", "chmod", "chown",
        "mount", "umount", "reboot", "shutdown", "setprop", "insmod", "rmmod",
        "app_process", "magisk", "su ", "su\t", "/system/bin/sh", "/system/xbin/su",
    )

    private val PROTECTED_PATHS = listOf(
        "/system", "/vendor", "/product", "/data/system", "/proc/", "/sys/",
        "/dev/block", "/metadata/",
    )

    private val PM_ALLOWED = setOf("list", "path", "dump")
    private val AM_ALLOWED = setOf("start", "force-stop")
    private val SETTINGS_ALLOWED = setOf("get", "list")
    private val INPUT_ALLOWED = setOf("tap", "swipe", "text", "keyevent", "drag")

    fun check(rawCmd: String, allowArbitrary: Boolean): Decision {
        val cmd = rawCmd.trim()
        if (cmd.isEmpty()) return Decision(false, Reason.EMPTY)
        if (allowArbitrary) return Decision(true)
        if (SHELL_OPERATORS.any { cmd.contains(it) }) {
            return Decision(false, Reason.OPERATOR)
        }
        val lowered = cmd.lowercase()
        DESTRUCTIVE_PATTERNS.firstOrNull { lowered.contains(it) }?.let {
            return Decision(false, Reason.DESTRUCTIVE, it.trim())
        }
        PROTECTED_PATHS.firstOrNull { lowered.contains(it) }?.let {
            return Decision(false, Reason.PROTECTED_PATH, it)
        }
        val tokens = cmd.split(Regex("\\s+"))
        val head = tokens[0].lowercase()
        if (head !in ALLOWED_HEADS) return Decision(false, Reason.DISALLOWED, head)
        val sub = tokens.getOrNull(1)?.lowercase()
        when (head) {
            "pm" -> if (sub == null || sub !in PM_ALLOWED) {
                return Decision(false, Reason.SUBCOMMAND, "pm ${sub ?: ""}".trim())
            }

            "am" -> if (sub == null || sub !in AM_ALLOWED) {
                return Decision(false, Reason.SUBCOMMAND, "am ${sub ?: ""}".trim())
            }

            "settings" -> if (sub == null || sub !in SETTINGS_ALLOWED) {
                return Decision(false, Reason.SUBCOMMAND, "settings ${sub ?: ""}".trim())
            }

            "input" -> if (sub == null || sub !in INPUT_ALLOWED) {
                return Decision(false, Reason.SUBCOMMAND, "input ${sub ?: ""}".trim())
            }

            "uiautomator" -> {
                if (sub != "dump") {
                    return Decision(false, Reason.SUBCOMMAND, "uiautomator ${sub ?: ""}".trim())
                }
                val path = tokens.drop(2).lastOrNull { !it.startsWith("-") }
                if (path != null && !path.startsWith("/sdcard/")) {
                    return Decision(false, Reason.PROTECTED_PATH, path)
                }
            }
        }
        return Decision(true)
    }

    fun message(decision: Decision): String {
        val specific = when (decision.reason) {
            Reason.EMPTY -> NodeController.str(R.string.command_blocked_empty)
            Reason.OPERATOR -> NodeController.str(R.string.command_blocked_operator)
            Reason.DISALLOWED -> NodeController.str(R.string.command_blocked_head, decision.detail)
            Reason.DESTRUCTIVE -> NodeController.str(R.string.command_blocked_destructive, decision.detail)
            Reason.PROTECTED_PATH -> NodeController.str(R.string.command_blocked_path, decision.detail)
            Reason.SUBCOMMAND -> NodeController.str(R.string.command_blocked_subcommand, decision.detail)
            null -> ""
        }
        return specific + "\n" + NodeController.str(R.string.command_blocked_hint)
    }
}
