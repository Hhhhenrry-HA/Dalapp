package com.henry.dalapp.server

import java.nio.file.Files
import java.nio.file.Path

/**
 * A project's registered tool folders come before the host's minimal search path, so the
 * project's own git and JDK are found first. The assistant's own workspace passes none.
 */
internal fun commandSearchPath(toolDirs: List<Path>, base: List<String>, separator: Char): String =
    (toolDirs.map(Path::toString) + base).joinToString(separator.toString())

/**
 * Build tools such as gradlew read JAVA_HOME. A registered `bin` folder holding [javaExecutable]
 * names a JDK; the first one wins. Read when each command starts, so a removed JDK simply stops matching.
 */
internal fun commandJavaHome(toolDirs: List<Path>, javaExecutable: String): Path? = toolDirs.firstOrNull { dir ->
    dir.fileName?.toString().equals("bin", ignoreCase = true) && Files.isRegularFile(dir.resolve(javaExecutable))
}?.parent
