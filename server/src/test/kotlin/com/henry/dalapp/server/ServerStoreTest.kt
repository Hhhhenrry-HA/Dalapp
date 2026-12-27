package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRun
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

class ServerStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val assistant = HostAssistant(UUID.randomUUID().toString(), "助手", "model")
    private val owner = assistant.id
    private val question = AgentMessage(role = MessageRole.USER, content = "request")
    private val run = HostRun(UUID.randomUUID().toString(), "RUNNING")

    @Test fun `an unknown data tree cannot produce a blank installation`() {
        val root = folder.newFolder().toPath()
        val data = Files.writeString(root.resolve("config.json"), "preserve")
        assertThrows(IllegalStateException::class.java) { ServerStore(root).close() }
        assertEquals("preserve", Files.readString(data))
        assertTrue(Files.notExists(root.resolve("server.sqlite")))
    }

    @Test fun `missing database beside a socket or unexpected lock is not a new identity`() {
        for (name in listOf("api.sock", "server.lock")) {
            val root = folder.newFolder().toPath()
            val existing = Files.writeString(root.resolve(name), "preserve")
            assertThrows(IllegalStateException::class.java) { ServerStore(root).close() }
            assertEquals("preserve", Files.readString(existing))
            assertTrue(Files.notExists(root.resolve("server.sqlite")))
        }
        val fresh = folder.newFolder().toPath()
        Files.createFile(fresh.resolve("server.lock"))
        val identity = ServerStore(fresh).use { it.config().serverId }
        ServerStore(fresh).use { assertEquals(identity, it.config().serverId) }
    }

    @Test fun `unknown schema is never replaced or reset`() {
        val root = folder.newFolder().toPath()
        ServerStore(root).use { assertTrue(it.create(assistant)) }
        val url = "jdbc:sqlite:${root.resolve("server.sqlite").toUri().toASCIIString()}"
        DriverManager.getConnection(url).use { it.createStatement().use { s -> s.execute("PRAGMA user_version=999") } }
        assertThrows(IllegalStateException::class.java) { ServerStore(root).close() }
        DriverManager.getConnection(url).use { db ->
            db.createStatement().use { query ->
                query.executeQuery("PRAGMA user_version").use { assertTrue(it.next()); assertEquals(999, it.getInt(1)) }
                query.executeQuery("SELECT id FROM assistants").use { assertTrue(it.next()); assertEquals(owner, it.getString(1)) }
            }
        }
    }

    @Test fun `an admission conflict leaves no extra question and a failed final batch remains active`() {
        val root = folder.newFolder().toPath()
        ServerStore(root).use { db ->
            assertTrue(db.create(assistant))
            db.begin(owner, question, run)
            assertThrows(SQLException::class.java) {
                db.begin(owner, question.copy(id = "extra"), run.copy(id = "other"))
            }
            assertThrows(SQLException::class.java) {
                db.publish(owner, run.copy(status = "SUCCEEDED"), listOf(question.copy(id = "partial"), question), finished = true)
            }
        }
        ServerStore(root).use { db ->
            assertEquals(listOf(question), db.history(owner))
            assertEquals(listOf(owner to run), db.activeRuns())
            assertNull(db.run(owner, "other"))
            db.publish(owner, run.copy(status = "STOPPED"), finished = true)
            db.retire(owner)
            assertNull(db.run(owner, run.id))
            assertEquals(0L, db.tail(owner))
            assertFalse(db.create(assistant))
        }
    }

    @Test fun `schema 4 command grants are dropped on upgrade, keeping assistants and schedules`() {
        val root = folder.newFolder().toPath()
        val task = com.henry.dalapp.host.HostTask(UUID.randomUUID().toString(), "Report", "Run it",
            com.henry.dalapp.tasks.TaskTiming("2030-01-01T09:00", "UTC", com.henry.dalapp.tasks.TaskRepeat.INTERVAL),
            assistant.modelId, com.henry.dalapp.agent.ApprovalMode.ASK, nextAt = 1)
        ServerStore(root).use { db ->
            assertTrue(db.create(assistant))
            assertTrue(db.createTask(owner, task))
        }
        // Frozen schema-4 shape: the profile and the task each carried a separate command grant.
        val grant = """{"scope":"WORKSPACE","approval":"AUTO","revision":2}"""
        val url = "jdbc:sqlite:${root.resolve("server.sqlite").toUri().toASCIIString()}"
        DriverManager.getConnection(url).use { it.createStatement().use { s ->
            s.execute("UPDATE assistants SET profile=json_set(profile,'$.commands',json('$grant'))")
            s.execute("UPDATE tasks SET spec=json_set(spec,'$.commands',json('$grant'))")
            s.execute("DROP TABLE link_runs")
            s.execute("DROP TABLE remote_handoffs")
            s.execute("DROP TABLE family_links")
            s.execute("DROP TABLE project_phone_grants")
            s.execute("DROP TABLE project_grants")
            s.execute("DROP TABLE projects")
            s.execute("DROP TABLE client_runs")
            s.execute("DROP TABLE client_grants")
            s.execute("DROP TABLE friend_portrait")
            s.execute("DROP TABLE generated_media_block")
            s.execute("DROP TABLE generated_media")
            s.execute("DROP TABLE provider_vault")
            s.execute("PRAGMA user_version=4")
        } }
        ServerStore(root).use { db ->
            assertEquals(listOf(assistant), db.assistants())
            assertEquals(listOf(task), db.tasks(owner))
        }
    }
}
