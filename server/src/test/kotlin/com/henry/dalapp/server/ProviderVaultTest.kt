package com.henry.dalapp.server

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager

class ProviderVaultTest {
    @get:Rule val folder = TemporaryFolder()
    private val secret = "dalapp-test-key-only-not-credentials-01"
    // Frozen v5 sharing payload, not serialization through the current ProviderProfile implementation.
    private val payload = """{"id":"a","name":"Personal API","apiKey":"$secret"}"""

    @Test fun `updates and restarts use the same key and the database and WAL omit the secret`() {
        val root = folder.newFolder().toPath()
        val path = root.resolve(ProviderVault.KEY_FILE)
        val key = ServerStore(root).use { store ->
            store.share("sync", "a", 1, payload, emptySet())
            store.share("sync", "a", 2, payload, emptySet())
            assertEquals(2L, store.config().providers.getValue("a").revision)
            assertFilesDoNotContainSecret(root)
            if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path))
            }
            Files.readAllBytes(path)
        }
        ServerStore(root).use { store ->
            assertEquals(secret, store.config().providers.getValue("a").item?.apiKey)
            assertArrayEquals(key, Files.readAllBytes(path))
            store.share("sync", "a", 3, null, emptySet())
            assertNull(store.config().providers.getValue("a").item)
        }
        assertFilesDoNotContainSecret(root)
    }

    @Test fun `an offline restart preserves a model selection without a grant and never treats it as follow chat`() {
        val root = folder.newFolder().toPath()
        val selection = com.henry.dalapp.host.HostCompaction(80, secret)
        ServerStore(root).use { store ->
            val sharing = ServerSharing(store)
            val save = com.henry.dalapp.host.HostRequest(com.henry.dalapp.host.HOST_COMPACTION_POLICY,
                revision = 5, compaction = selection)
            assertTrue(sharing.sync(save).ok)
            assertFilesDoNotContainSecret(root)
        }
        ServerStore(root).use { store ->
            val restored = store.config()
            assertEquals(Revision(5, selection), restored.policy)
            assertNull(restored.summaryPreset(com.henry.dalapp.agent.ModelPreset(name = "main", model = "answer")))
        }
    }

    @Test fun `missing or wrong key cannot overwrite credentials in a running or restarted daemon`() {
        val root = folder.newFolder().toPath()
        val path = root.resolve(ProviderVault.KEY_FILE)
        val key = ServerStore(root).use { store ->
            store.share("sync", "a", 1, payload, emptySet())
            Files.readAllBytes(path).also { key ->
                Files.write(path, key.map { (it.toInt() xor 1).toByte() }.toByteArray())
                assertThrows(ProviderStorageKeyUnavailable::class.java) { store.share("sync", "a", 2, null, emptySet()) }
            }
        }
        assertThrows(ProviderStorageKeyUnavailable::class.java) { ServerStore(root).close() }
        Files.delete(path)
        assertThrows(ProviderStorageKeyUnavailable::class.java) { ServerStore(root).close() }
        assertFalse(Files.exists(path))
        if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
        Files.write(path, key)
        ServerStore(root).use { store ->
            val restored = store.config().providers.getValue("a")
            assertEquals(1L, restored.revision)
            assertEquals(secret, restored.item?.apiKey)
        }
    }

    @Test fun `a key with unexpected access cannot authorize writes or reopen the vault`() {
        val root = folder.newFolder().toPath()
        val path = root.resolve(ProviderVault.KEY_FILE)
        val restore: () -> Unit
        val key = ServerStore(root).use { store ->
            store.share("sync", "a", 1, payload, emptySet())
            val original = Files.readAllBytes(path)
            if (windowsHost) {
                val plain = WindowsUserProtection.unprotect(original)
                try {
                    assertEquals(ProviderVault.KEY_BYTES, plain.size)
                    assertFalse(plain.contentEquals(original))
                } finally { plain.fill(0) }
                val view = Files.getFileAttributeView(path, java.nio.file.attribute.AclFileAttributeView::class.java)
                val before = view.acl
                assertEquals(view.owner, before.single().principal())
                // Exercise an extra ACE without exposing the disposable key to any other account.
                val extra = java.nio.file.attribute.AclEntry.newBuilder(before.single())
                    .setPermissions(java.nio.file.attribute.AclEntryPermission.READ_DATA).build()
                view.acl = before + extra
                restore = { view.acl = before }
            } else {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r-----"))
                restore = { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")) }
            }
            assertThrows(ProviderStorageKeyUnavailable::class.java) { store.share("sync", "a", 2, null, emptySet()) }
            original
        }
        assertThrows(ProviderStorageKeyUnavailable::class.java) { ServerStore(root).close() }
        assertArrayEquals(key, Files.readAllBytes(path))
        restore()
        ServerStore(root).use { assertEquals(secret, it.config().providers.getValue("a").item?.apiKey) }
    }

    @Test fun `legacy migration resumes with its staged key preserves revisions and rejects row substitution`() {
        val root = folder.newFolder().toPath()
        val path = root.resolve(ProviderVault.KEY_FILE)
        val serverId = ServerStore(root).use { it.config().serverId }
        // Recreate the persisted v5 shape; leave the published key in place to model interruption before migration commit.
        sql(root) { db ->
            db.createStatement().use {
                it.execute("DROP TABLE provider_vault")
                it.dropSchema8Tables()
                it.execute("PRAGMA user_version=5")
                it.execute("INSERT INTO sharing VALUES ('sync','revoked',9,NULL)")
            }
            db.prepareStatement("INSERT INTO sharing VALUES ('sync','a',7,?)").use {
                it.setString(1, payload)
                it.executeUpdate()
            }
        }
        val staged = Files.readAllBytes(path)
        assertTrue(Files.readAllBytes(root.resolve("server.sqlite")).toString(ISO_8859_1).contains(secret))
        ServerStore(root).use { store ->
            val config = store.config()
            assertEquals(serverId, config.serverId)
            assertEquals(7L, config.providers.getValue("a").revision)
            assertEquals(secret, config.providers.getValue("a").item?.apiKey)
            assertEquals(Revision<Nothing>(9L, null), config.providers.getValue("revoked"))
            assertFilesDoNotContainSecret(root)
        }
        assertArrayEquals(staged, Files.readAllBytes(path))
        sql(root) { db -> db.createStatement().use { it.execute("UPDATE sharing SET revision=8 WHERE kind='sync' AND id='a'") } }
        ServerStore(root).use { store -> assertThrows(ProviderStorageKeyUnavailable::class.java) { store.config() } }
    }

    @Test fun `migrate existing MCP credentials and pairing without rekeying model records`() {
        val root = folder.newFolder().toPath()
        val token = java.util.UUID.randomUUID().toString()
        val mcp = """{"id":"m","name":"gateway","url":"https://example.org","headers":{"Authorization":"$secret"}}"""
        ServerStore(root).use { it.share("sync", "a", 1, payload, emptySet()) }
        sql(root) { db ->
            db.createStatement().use { it.dropSchema8Tables(); it.execute("PRAGMA user_version=6") }
            db.prepareStatement("UPDATE device SET token=?").use { it.setString(1, token); it.executeUpdate() }
            db.prepareStatement("INSERT INTO sharing VALUES ('mcp','m',4,?)").use { it.setString(1, mcp); it.executeUpdate() }
        }
        ServerStore(root).use { store ->
            assertEquals(secret, store.config().providers.getValue("a").item?.apiKey)
            assertEquals(secret, store.config().mcps.getValue("m").item?.headers?.get("Authorization"))
            store.share("mcp", "m", 5, mcp, emptySet())
        }
        ServerStore(root).use { store ->
            assertEquals(token, store.config().token)
            assertEquals(5L, store.config().mcps.getValue("m").revision)
            assertFilesDoNotContainSecret(root)
            assertFalse(Files.readAllBytes(root.resolve("server.sqlite")).toString(ISO_8859_1).contains(token))
        }
    }

    @Test fun `schema 7 migration preserves previous credentials and grants no service by default`() {
        val root = folder.newFolder().toPath()
        val token = java.util.UUID.randomUUID().toString()
        ServerStore(root).use { store ->
            store.pair(token)
            store.share("sync", "a", 1, payload, emptySet())
        }
        val key = Files.readAllBytes(root.resolve(ProviderVault.KEY_FILE))
        sql(root) { db -> db.createStatement().use { it.dropSchema8Tables(); it.execute("PRAGMA user_version=7") } }
        ServerStore(root).use { store ->
            val config = store.config()
            assertTrue(config.services.isEmpty())
            assertEquals(token, config.token)
            assertEquals(secret, config.providers.getValue("a").item?.apiKey)
            assertArrayEquals(key, Files.readAllBytes(root.resolve(ProviderVault.KEY_FILE)))
            store.share("service", "search", 1, """{"search":{"provider":"EXA","apiKey":"$secret"}}""", emptySet())
            assertFilesDoNotContainSecret(root)
        }
        ServerStore(root).use { store ->
            assertEquals(secret, store.config().services.getValue("search").item?.search?.apiKey)
            store.share("service", "search", 2, null, emptySet())
            assertFilesDoNotContainSecret(root)
        }
        ServerStore(root).use { store -> assertEquals(Revision<Nothing>(2L, null), store.config().services.getValue("search")) }
    }

    private fun assertFilesDoNotContainSecret(root: Path) {
        for (name in listOf("server.sqlite", "server.sqlite-wal", "server.sqlite-journal")) {
            val path = root.resolve(name)
            assertFalse(Files.exists(path) && Files.readAllBytes(path).toString(ISO_8859_1).contains(secret))
        }
    }

    private fun java.sql.Statement.dropSchema8Tables() {
        execute("DROP TABLE link_runs")
        execute("DROP TABLE remote_handoffs")
        execute("DROP TABLE family_links")
        execute("DROP TABLE project_phone_grants")
        execute("DROP TABLE project_grants")
        execute("DROP TABLE projects")
        execute("DROP TABLE client_runs")
        execute("DROP TABLE client_grants")
        execute("DROP TABLE friend_portrait")
        execute("DROP TABLE generated_media_block")
        execute("DROP TABLE generated_media")
    }

    private fun sql(root: Path, action: (Connection) -> Unit) {
        DriverManager.getConnection("jdbc:sqlite:${root.resolve("server.sqlite").toUri().toASCIIString()}").use(action)
    }
}
