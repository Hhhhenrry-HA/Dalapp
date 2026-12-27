package com.henry.dalapp.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/** A project's tool folders reach its commands first; the assistant's own workspace keeps the minimal environment. */
class CommandToolDirsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `a bin folder holding java names the JDK, other folders do not`() {
        val git = folder.newFolder("git", "cmd").toPath()
        Files.writeString(git.resolve("java"), "")
        val jre = folder.newFolder("jre", "bin").toPath()
        val jdk = folder.newFolder("jdk", "bin").toPath()
        Files.writeString(jdk.resolve("java"), "")
        assertEquals(jdk.parent, commandJavaHome(listOf(git, jre, jdk), "java"))
        assertNull(commandJavaHome(listOf(git, jre), "java"))
        assertNull(commandJavaHome(emptyList(), "java"))
    }

    @Test fun `Linux commands search the project's tool folders before the account path`() {
        val tools = listOf(Path.of("/opt/git/bin"), Path.of("/opt/jdk/bin"))
        val project = linuxEnvironment("/home/dalapp", tools, Path.of("/opt/jdk"))
        val path = project.getValue("PATH").split(':')
        assertEquals(tools.map(Path::toString), path.take(2))
        assertEquals(linuxEnvironment("/home/dalapp", emptyList(), null).getValue("PATH").split(':'), path.drop(2))
        assertEquals(Path.of("/opt/jdk").toString(), project["JAVA_HOME"])

        val own = linuxEnvironment("/home/dalapp", emptyList(), null)
        assertFalse("JAVA_HOME" in own)
    }

    @Test fun `Windows commands search the project's tool folders first and get JAVA_HOME`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val system = Path.of("C:\\Windows\\System32")
        val windows = Path.of("C:\\Windows")
        val git = Path.of("D:\\Git\\cmd")
        val jdk = Path.of("D:\\Android\\Android Studio\\jbr")
        val daemon = mapOf("JAVA_HOME" to "C:\\daemon\\jdk", "PATH" to "C:\\daemon\\bin", "TEMP" to "C:\\Temp")

        val project = windowsEnvironment(system, windows, "git status", listOf(git, jdk.resolve("bin")), jdk, daemon::get)
        val path = project.getValue("PATH").split(';')
        assertEquals(listOf(git.toString(), jdk.resolve("bin").toString()), path.take(2))
        assertEquals(system.toString(), path[2])
        assertEquals(jdk.toString(), project["JAVA_HOME"])
        assertEquals("C:\\Temp", project["TEMP"])

        // The daemon's own PATH and JAVA_HOME never leak into either kind of workspace.
        val own = windowsEnvironment(system, windows, "git status", emptyList(), null, daemon::get)
        assertEquals(path.drop(2), own.getValue("PATH").split(';'))
        assertFalse("JAVA_HOME" in own)
    }
}
