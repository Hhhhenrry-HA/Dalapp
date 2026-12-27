package com.henry.dalapp.server

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal val windowsHost get() = System.getProperty("os.name").startsWith("Windows ")

/** Junctions do not require Developer Mode or administrator privileges. Remove the alias before
 * JUnit's recursive cleanup can traverse it, even when the assertion fails. */
internal inline fun <T> withDirectoryAlias(alias: Path, target: Path, test: () -> T): T {
    if (windowsHost) {
        val cmd = Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe")
        val process = ProcessBuilder(cmd.toString(), "/d", "/c", "mklink", "/J", alias.toString(), target.toString()).start()
        try {
            check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0)
        } finally { if (process.isAlive) process.destroyForcibly() }
    } else Files.createSymbolicLink(alias, target)
    return try { test() } finally { Files.deleteIfExists(alias) }
}
