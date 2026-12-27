package com.henry.dalapp.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The subset of gitignore that project searches rely on; anything unsupported must show more, never less. */
class GitIgnoreTest {
    private fun ignored(rules: String, path: String, directory: Boolean = false, at: String = "") =
        listOf(GitIgnoreFile(at, rules)).ignores(path, directory)

    @Test fun `comments, blank lines and escapes`() {
        val rules = "# build output\n\n\\#hash\n\\!bang\ntrail\\ \nspaces   \r\n"
        assertFalse(ignored(rules, "# build output"))
        assertTrue(ignored(rules, "#hash"))
        assertTrue(ignored(rules, "!bang"))
        assertTrue(ignored(rules, "trail "))
        assertTrue(ignored(rules, "spaces"))
        assertFalse(ignored(rules, "spaces   "))
    }

    @Test fun `a name without a slash matches at any depth, a trailing slash only directories`() {
        assertTrue(ignored("build/", "build", directory = true))
        assertTrue(ignored("build/", "app/build", directory = true))
        assertFalse(ignored("build/", "build", directory = false))
        assertTrue(ignored("*.log", "logs/debug.log"))
        assertFalse(ignored("*.log", "debug.log.txt"))
        assertTrue(ignored("?.txt", "a.txt"))
        assertFalse(ignored("?.txt", "ab.txt"))
    }

    @Test fun `a leading or middle slash anchors to the ignore file's directory`() {
        assertTrue(ignored("/local.properties", "local.properties"))
        assertFalse(ignored("/local.properties", "app/local.properties"))
        assertTrue(ignored("doc/*.txt", "doc/a.txt"))
        assertFalse(ignored("doc/*.txt", "doc/sub/a.txt"))
        assertFalse(ignored("doc/*.txt", "src/doc/a.txt"))
        // A nested file's rules are relative to its own directory and say nothing outside it.
        assertTrue(ignored("/gen", "app/gen", directory = true, at = "app"))
        assertFalse(ignored("/gen", "gen", directory = true, at = "app"))
        assertFalse(ignored("/gen", "app/src/gen", directory = true, at = "app"))
    }

    @Test fun `double asterisks match across directories only as whole segments`() {
        assertTrue(ignored("**/cache", "cache", directory = true))
        assertTrue(ignored("**/cache", "a/b/cache", directory = true))
        assertTrue(ignored("a/**/b", "a/b"))
        assertTrue(ignored("a/**/b", "a/x/y/b"))
        assertTrue(ignored("out/**", "out/x/y"))
        assertFalse(ignored("out/**", "out", directory = true))
        // Elsewhere consecutive asterisks are one ordinary asterisk.
        assertTrue(ignored("/a**z", "abcz"))
        assertFalse(ignored("/a**z", "ab/cz"))
    }

    @Test fun `the last matching rule wins and a deeper file overrides a shallower one`() {
        assertFalse(ignored("*.log\n!keep.log", "keep.log"))
        assertTrue(ignored("!keep.log\n*.log", "keep.log"))
        val files = listOf(GitIgnoreFile("", "*.gen"), GitIgnoreFile("app", "!kept.gen"))
        assertFalse(files.ignores("app/kept.gen", false))
        assertTrue(files.ignores("app/other.gen", false))
        assertTrue(files.ignores("kept.gen", false))
    }

    @Test fun `unsupported syntax never matches`() {
        assertFalse(ignored("[abc].txt", "a.txt"))
        assertFalse(ignored("dangling\\", "dangling"))
        // An unsupported negation does not re-include either.
        assertTrue(ignored("*.txt\n![abc].txt", "a.txt"))
        assertEquals(emptyList<GitIgnoreRule>(), GitIgnoreFile("", "/\n!/\n#x").rules)
    }
}
