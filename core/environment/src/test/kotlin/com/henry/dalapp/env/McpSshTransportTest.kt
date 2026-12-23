package com.henry.dalapp.env

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Local Linux fixture for the SSH byte protocol. No SSH server, package download, or registry. */
class McpSshTransportTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = "a".repeat(32)

    @Test fun coordinatesExcludeOptionsPathsAndArbitrarySpecs() {
        for (spec in listOf("--yes", "../../foo", "@scope/../x", "pkg;whoami", "x@npm:y", "file:pkg", "test@*", "https://example.test/foo")) {
            assertNull(McpNpm.coordinate(spec))
        }
        assertEquals("@scope/mcp" to "latest", McpNpm.coordinate("@scope/mcp"))
        assertEquals("service" to "1.0.0-rc.1", McpNpm.coordinate("service@1.0.0-rc.1"))
    }

    @Test fun isolatedStdioRoundTripPreservesArgsAndRejectsChangedSchemaAndOwner() {
        assumeTrue(System.getProperty("os.name") == "Linux" && File("/usr/bin/python3").canExecute() &&
            listOf("/usr/bin/node", "/usr/local/bin/node").any { File(it).canExecute() })
        val home = temp.newFolder("home with ' spaces")
        val installation = home.resolve(".dalapp-mcp/$id")
        val module = installation.resolve("node_modules/@example/fixture")
        check(module.mkdirs())
        installation.resolve(".owner").writeText(id)
        module.resolve("package.json").writeText("""{"name":"@example/fixture","version":"1.2.3","bin":{"demo":"main.js"}}""")
        module.resolve("main.js").writeText("""
            const rl = require('node:readline').createInterface({input:process.stdin});
            let initialized = false;
            rl.on('line', line => {
              const q = JSON.parse(line);
              if (q.method === 'notifications/initialized') { initialized=true; return; }
              let result;
              if (q.method === 'initialize') result={protocolVersion:q.params.protocolVersion};
              else if (initialized && q.method === 'tools/list') result={tools:[{name:'echo',inputSchema:{type:'object'}}]};
              else if (initialized && q.method === 'tools/call') result={content:[{type:'text', text:process.argv[2]+q.params.arguments.message}]};
              else process.exit(1);
              console.log(JSON.stringify({jsonrpc:'2.0',id:q.id,result}));
            });
        """.trimIndent())
        val literal = "hello ' ; echo unexpected; "
        fun exchange(action: String, schema: String = "object"): JsonObject {
            val payload = buildJsonObject {
                put("action", action); put("package", "@example/fixture"); put("revision", "1.2.3")
                put("id", id); put("entry", "demo"); put("run", "b".repeat(32))
                putJsonArray("args") { add(literal) }; put("tool", "echo"); put("description", "")
                putJsonObject("schema") { put("type", schema) }; putJsonObject("arguments") { put("message", "世界") }
            }
            val process = ProcessBuilder("/bin/sh", "-c", McpSshTransport.command).directory(home).apply {
                environment().clear(); environment()["HOME"] = home.absolutePath; environment()["PATH"] = "/usr/bin:/bin"
                redirectError(ProcessBuilder.Redirect.INHERIT)
            }.start()
            try {
                process.outputStream.use { it.write(McpSshTransport.encode(payload)) }
                assertTrue(process.waitFor(12, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue())
                return Json.parseToJsonElement(process.inputStream.bufferedReader().readText()).jsonObject
            } finally { if (process.isAlive) process.destroyForcibly() }
        }
        assertEquals(JsonPrimitive(true), exchange("list")["ok"])
        val text = exchange("call").getValue("data").jsonObject.getValue("content").jsonArray.single().jsonObject["text"]
        assertEquals(JsonPrimitive(literal + "世界"), text)
        assertEquals(JsonPrimitive("changed"), exchange("call", "array")["code"])
        installation.resolve(".owner").writeText("not-owned")
        assertEquals(JsonPrimitive(false), exchange("remove")["ok"])
        assertTrue(module.isDirectory)
        installation.resolve(".owner").writeText(id)
        assertEquals(JsonPrimitive(true), exchange("remove")["ok"])
        assertFalse(installation.exists())
    }
}
