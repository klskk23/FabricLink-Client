package com.fancywan.fabriclink.tunnel

/**
 * Profile directives that can execute programs, expose control interfaces, or
 * read/write arbitrary local paths. Same rules as the desktop service
 * (desktop/service/internal/profile/denylist.go) and the server; keep in sync.
 */
object Denylist {
    data class Violation(val line: Int, val directive: String, val reason: String) {
        override fun toString() = "line $line: $directive ($reason)"
    }

    private val denied = mapOf(
        "up" to "runs a program", "down" to "runs a program", "route-up" to "runs a program",
        "route-pre-down" to "runs a program", "ipchange" to "runs a program", "client-connect" to "runs a program",
        "client-disconnect" to "runs a program", "learn-address" to "runs a program", "tls-verify" to "runs a program",
        "auth-user-pass-verify" to "runs a program", "plugin" to "loads a shared library", "dns-updown" to "runs a program",
        "management" to "opens a control interface", "management-client" to "opens a control interface",
        "management-hold" to "control interface", "management-query-passwords" to "control interface",
        "config" to "reads a local file", "cd" to "changes directory", "chroot" to "changes root",
        "log" to "writes a local file", "log-append" to "writes a local file", "writepid" to "writes a local file",
        "status" to "writes a local file", "tmp-dir" to "local path", "daemon" to "detaches the process",
        "tls-export-cert" to "writes a local file",
    )

    /** Directives only allowed in inline (<name>...</name>) form. */
    private val fileArg = setOf(
        "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2", "dh", "pkcs12", "extra-certs", "secret", "crl-verify",
    )

    private val space = Regex("\\s+")

    /**
     * Returns every denied directive in [content]. Inline data blocks (<ca>, <tls-crypt>, ...)
     * are skipped; <connection> blocks contain directives and are checked like the top level.
     */
    fun check(content: String): List<Violation> {
        val out = mutableListOf<Violation>()
        var inline = ""
        content.split("\n").forEachIndexed { i, raw ->
            val line = raw.trimEnd('\r').trim()
            val n = i + 1
            if (inline.isNotEmpty()) {
                if (line.equals("</$inline>", ignoreCase = true)) inline = ""
                return@forEachIndexed
            }
            if (line.isEmpty() || line[0] == '#' || line[0] == ';') return@forEachIndexed
            if (line.startsWith("<") && line.endsWith(">")) {
                val tag = line.trim('<', '>', '/', ' ').lowercase()
                if (tag != "connection" && !line.startsWith("</")) inline = tag
                return@forEachIndexed
            }
            val f = line.split(space)
            val name = f[0].lowercase().removePrefix("--")
            val reason = denied[name]
            when {
                reason != null -> out += Violation(n, name, reason)
                name in fileArg && f.size > 1 && !(name == "tls-auth" && f.size == 2 && (f[1] == "0" || f[1] == "1")) ->
                    out += Violation(n, name, "references a local file; only inline form is allowed")
                name == "auth-user-pass" && f.size > 1 -> out += Violation(n, name, "references a local credentials file")
            }
        }
        return out
    }
}
