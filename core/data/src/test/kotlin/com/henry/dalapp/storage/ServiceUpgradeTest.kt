package com.henry.dalapp.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServiceUpgradeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val mainName = LocalDatabases.build(context).use { checkNotNull(it.main.openHelper.databaseName) }
    private val hostKey = "SHA256:${"A".repeat(43)}"
    private val grant = """{"version":1,"hostKey":"$hostKey","assistantIds":["owner"]}"""

    // Exact Dalapp CREATE statements and identity hashes from the published APKs' classes4.dex,
    // one statement per line (including FTS triggers). Never generate a historical DB from today's entities.
    private fun seed(release: String, version: Int, secrets: Boolean = false) {
        context.openOrCreateDatabase(mainName, Context.MODE_PRIVATE, null).use { db ->
            checkNotNull(javaClass.getResourceAsStream("/room/$release.sql")).bufferedReader().useLines { lines ->
                lines.forEach { db.execSQL(it) }
            }
            fun value(name: String) = if (secrets) "fixture:$name" else ""
            db.execSQL("INSERT INTO provider_profiles VALUES ('p','Service','ANTHROPIC','https://example.invalid',?,'BEARER',17)",
                arrayOf(value("key")))
            db.execSQL("INSERT INTO provider_models VALUES ('m','p','model','Model',256000,16000,1,0,1,'AUTO',0.25,0)")
            db.execSQL("INSERT INTO mcp_servers VALUES ('tool','Tools','https://example.invalid/mcp',?,1,42)",
                arrayOf(value("headers")))
            db.execSQL("INSERT INTO ssh_environments VALUES ('ssh','Server','host.invalid',2222,'user','PASSWORD',?,?,?,'/srv',43,?)",
                arrayOf(value("password"), value("pem"), value("phrase"), if (version == 10) hostKey else grant))
            val workspace = if (version == 10) "''" else "NULL"
            db.execSQL("INSERT INTO conversations VALUES ('owner','Alice','m','AUTO','ASK',$workspace,0,1,2)")
            db.execSQL("INSERT INTO local_assistants VALUES ('owner','test','','e5fa6ee9-6b23-4ddb-84b5-71f89dbeab27')")
            db.execSQL("INSERT INTO messages VALUES ('q','owner',0,'USER','question','[]','[]','[]',NULL,NULL,NULL,NULL,NULL,NULL,3,0,NULL,NULL)")
            if (version == 11) db.execSQL("INSERT INTO assistant_home VALUES (0,'user')")
            db.version = version
        }
    }

    private fun LocalDatabases.repository(): DalappRepository {
        val root = context.filesDir
        return DalappRepository(this, AssistantDirectories(root.resolve("assistants"), main.memoryDao()),
            root.resolve("skills"), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")))
    }

    @Test fun upgradeKeepsTheConversationModelDeviceAndGrantAndDoesNotReseedDeletedServices() = runTest {
        seed("v0.0.15", 11)
        LocalDatabases.build(context).use { stores ->
            val repo = stores.repository()
            repo.openStorage()
            assertEquals("owner", repo.ensureAssistant())
            val original = repo.getMessages("owner").single()
            assertEquals("question", original.content)
            assertNull(original.delegationSource)
            val model = repo.getProviderProfiles().single().models.single()
            assertEquals("m", model.id)
            assertEquals(model.id, repo.getConversation("owner")?.presetId)
            assertEquals(16_000, model.maxOutputTokens)
            assertEquals(0.25, checkNotNull(model.temperature), 0.0)
            assertEquals("tool", repo.observeMcpServers().first().single().id)
            assertTrue(repo.observeSshEnvironments().first().single().allowsAssistant("owner"))
            stores.main.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE name IN " +
                "('provider_profiles','provider_models','mcp_servers','ssh_environments')").use { assertFalse(it.moveToFirst()) }
            repo.deleteMcpServer("tool")
        }
        LocalDatabases.build(context).use { stores ->
            val repo = stores.repository()
            repo.openStorage()
            assertEquals("owner", repo.ensureAssistant())
            assertTrue(repo.observeMcpServers().first().isEmpty())
            assertEquals("p", repo.getProviderProfiles().single().id)
            assertEquals(grant, stores.services.sshEnvironmentDao().getAll().single().assistantGrant)
        }
    }

    @Test fun skippingThePreviousReleaseResetsOnlyLegacyBusinessDataAndObsoleteDeviceConsent() = runTest {
        seed("v0.0.14", 10)
        val owner = LocalDatabases.build(context).use { stores ->
            val repo = stores.repository()
            repo.openStorage()
            assertNull(repo.getConversation("owner"))
            val device = repo.observeSshEnvironments().first().single()
            assertEquals("host.invalid", device.host)
            assertEquals(2222, device.port)
            assertFalse(device.assistantAllowed)
            assertEquals("tool", repo.observeMcpServers().first().single().id)
            assertEquals("m", repo.getProviderProfiles().single().models.single().id)
            repo.ensureAssistant()
        }
        assertNotEquals("owner", owner)
        LocalDatabases.build(context).use { stores ->
            val repo = stores.repository()
            repo.openStorage()
            assertEquals(owner, repo.ensureAssistant())
            assertEquals("ssh", repo.observeSshEnvironments().first().single().id)
        }
    }

    @Test fun retryAfterDestinationCommitKeepsOriginalCiphertextAndDoesNotDuplicateRows() = runTest {
        seed("v0.0.15", 11, secrets = true)
        // Force Room's final business schema validation to fail after the service transaction committed.
        context.openOrCreateDatabase(mainName, Context.MODE_PRIVATE, null).use { it.execSQL("DROP INDEX index_request_logs_createdAt") }
        LocalDatabases.build(context).use { stores ->
            assertTrue(runCatching { stores.main.assistantDao().all() }.isFailure)
            assertEquals("fixture:key", stores.services.providerProfileDao().getProfiles().single().apiKey)
        }
        context.openOrCreateDatabase(mainName, Context.MODE_PRIVATE, null).use { db ->
            assertEquals(11, db.version)
            db.rawQuery("SELECT apiKey FROM provider_profiles", null).use { assertTrue(it.moveToFirst()); assertEquals("fixture:key", it.getString(0)) }
            db.execSQL("CREATE INDEX index_request_logs_createdAt ON request_logs(createdAt)")
        }
        LocalDatabases.build(context).use { stores ->
            assertEquals("owner", stores.main.assistantDao().all().single().conversationId)
            assertEquals("fixture:key", stores.services.providerProfileDao().getProfiles().single().apiKey)
            assertEquals("m", stores.services.providerProfileDao().getModels().single().id)
            assertEquals("fixture:headers", stores.services.mcpServerDao().getAll().single().encryptedHeadersJson)
            val device = stores.services.sshEnvironmentDao().getAll().single()
            assertEquals(listOf("fixture:password", "fixture:pem", "fixture:phrase", grant),
                listOf(device.encryptedPassword, device.encryptedPrivateKeyPem, device.encryptedPassphrase, device.assistantGrant))
        }
    }

    @Test fun existingDifferentConfigurationStopsBeforeAnyLegacyTableCanBeDropped() = runTest {
        seed("v0.0.14", 10)
        LocalDatabases.build(context).use { stores ->
            val other = McpServerEntity("tool", "Different", "https://other.invalid")
            stores.services.mcpServerDao().upsert(other)
            assertTrue(runCatching { stores.repository().openStorage() }.isFailure)
            assertEquals(other, stores.services.mcpServerDao().getAll().single())
            assertTrue(stores.services.providerProfileDao().getProfiles().isEmpty())
        }
        context.openOrCreateDatabase(mainName, Context.MODE_PRIVATE, null).use { db ->
            assertEquals(10, db.version)
            db.rawQuery("SELECT host FROM ssh_environments", null).use { assertTrue(it.moveToFirst()); assertEquals("host.invalid", it.getString(0)) }
            db.rawQuery("SELECT content FROM messages", null).use { assertTrue(it.moveToFirst()); assertEquals("question", it.getString(0)) }
        }
    }

    @Test fun anUnsupportedServiceVersionCannotBeResetOrAllowAnEarlyBusinessReset() = runTest {
        seed("v0.0.14", 10)
        val name = LocalDatabases.build(context).use { checkNotNull(it.services.openHelper.databaseName) }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE future_services (id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO future_services VALUES ('saved')")
            db.version = 99
        }
        LocalDatabases.build(context).use { stores ->
            assertTrue(runCatching { stores.repository().openStorage() }.isFailure)
        }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            assertEquals(99, db.version)
            db.rawQuery("SELECT id FROM future_services", null).use { assertTrue(it.moveToFirst()); assertEquals("saved", it.getString(0)) }
        }
        context.openOrCreateDatabase(mainName, Context.MODE_PRIVATE, null).use { db ->
            assertEquals(10, db.version)
            db.rawQuery("SELECT id FROM provider_profiles", null).use { assertTrue(it.moveToFirst()); assertEquals("p", it.getString(0)) }
        }
    }

    @Test fun losingOnlyTheBusinessFileKeepsServicesButCannotResurrectOldAssistantPermissions() = runTest {
        seed("v0.0.15", 11)
        LocalDatabases.build(context).use { it.repository().openStorage() }
        assertTrue(context.deleteDatabase(mainName))
        LocalDatabases.build(context).use { stores ->
            val repo = stores.repository()
            repo.openStorage()
            assertEquals("m", repo.observeProviderProfiles().first().single().models.single().id)
            assertEquals("tool", repo.observeMcpServers().first().single().id)
            val device = repo.observeSshEnvironments().first().single()
            assertEquals("ssh", device.id)
            assertFalse(device.assistantAllowed)
        }
    }
}
