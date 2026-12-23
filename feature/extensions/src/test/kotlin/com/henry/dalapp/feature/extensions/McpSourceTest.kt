package com.henry.dalapp.feature.extensions

import com.henry.dalapp.agent.McpServerConfig
import org.junit.Assert.*
import org.junit.Test

class McpSourceTest {
    @Test fun aRepositoryOrShellScriptNeverBecomesAnEndpointOrAnInstallation() {
        for (input in listOf("https://github.com/a/repo", "https://GITHUB.com./a/repo/tree/main", "git@github.com:a/repo.git",
            "https://raw.githubusercontent.com/a/repo/main/README.md", "npx -y a && whoami", "uvx foo", "npm install pkg", "git clone https://github.com/a/b")) {
            assertTrue(parseMcpInput(input).single().source is McpSource.Other)
        }
        assertTrue(parseMcpInput("https://api.githubcopilot.com/mcp/").single().source is McpSource.Http)
    }

    @Test fun singleSelectedServerReplacesEveryHeaderAndStartsDisabled() {
        val options = parseMcpInput("""{"mcpServers":{
            "one":{"url":"https://a.test/mcp","headers":{"Authorization":"a"}},
            "two":{"type":"http","url":"https://b.test/mcp","headers":{"X-Access":"b"}},
            "three":{"command":"npx","args":["-y","@example/test@1.2.3","hello world"]}
        }}""")
        val first = McpServerConfig(name = "first", url = "https://first.test", headers = mapOf("X-Secret" to "never"))
        val saved = first.replaceSource(options[0]).replaceSource(options[1])
        assertEquals("https://b.test/mcp", saved.url)
        assertEquals(mapOf("X-Access" to "b"), saved.headers)
        assertFalse(saved.enabled)
        assertTrue(saved.replaceSource(parseMcpInput("https://new.test/mcp").single()).headers.isEmpty())
        val npm = options[2].source as McpSource.Npm
        assertEquals("@example/test@1.2.3", npm.coordinate)
        assertEquals(listOf("hello world"), npm.arguments)
    }

    @Test fun ambiguousOrUnsupportedConfigsAreNotSilentlyReinterpreted() {
        for (json in listOf(
            """{"url":"https://a.test","command":"npx","args":["pkg"]}""",
            """{"command":"npx","args":["pkg"],"env":{"API_KEY":"value"}}""",
            """{"url":"https://a.test","headers":{"HOST":"a.test"}}""",
            """{"url":"https://a.test","headers":{"X":"one","x":"two"}}""",
            """{"type":"sse","url":"https://a.test/sse"}""",
            """{"command":"sh","args":["-c","npx foo"]}""",
            """{"command":"npx","args":["--package=foo","hello"]}""",
            """{"mcpServers":{"foo":{"url":"https://github.com/foo/repo"}}}""",
        )) assertTrue(parseMcpInput(json).single().source is McpSource.Other)
        assertTrue(parseMcpInput("npx -y @a/test@latest").single().source is McpSource.Npm)
        assertTrue(parseMcpInput("""{"servers":{"foo":{"type":"http","url":"https://example.test/mcp"}}}""").single().source is McpSource.Http)
    }
}
