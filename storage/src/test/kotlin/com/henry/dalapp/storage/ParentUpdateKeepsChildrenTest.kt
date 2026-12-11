package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 更新父行时不得级联删除子行。
 * 真实故障：会话/供应商用 INSERT OR REPLACE 更新，SQLite 先删旧行触发 ON DELETE CASCADE，
 * 切换模型后整段聊天记录被清空。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ParentUpdateKeepsChildrenTest {

    private lateinit var db: DalappDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DalappDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun updatingConversationKeepsMessages() = runTest {
        val dao = db.conversationDao()
        val conv = ConversationEntity(id = "c1", title = "你好啊", presetId = "m1")
        dao.upsert(conv)
        dao.upsertMessage(MessageEntity(id = "u1", conversationId = "c1", position = 0, role = "USER", content = "你好啊"))
        dao.upsertMessage(MessageEntity(id = "a1", conversationId = "c1", position = 1, role = "ASSISTANT", content = "你好"))

        dao.upsert(conv.copy(presetId = "m2"))

        assertEquals("m2", dao.findById("c1")?.presetId)
        assertEquals(listOf("u1", "a1"), dao.getMessages("c1").map { it.id })
    }

    @Test
    fun updatingProviderProfileKeepsModels() = runTest {
        val dao = db.providerProfileDao()
        val profile = ProviderProfileEntity(
            id = "p1", name = "中转", provider = "ANTHROPIC", baseUrl = "https://example.invalid",
            apiKey = "", modelListAuth = "BEARER", updatedAt = 1,
        )
        dao.upsertProfile(profile)
        dao.upsertModel(
            ProviderModelEntity(
                id = "m1", profileId = "p1", modelId = "claude", displayName = "claude",
                contextLength = 200_000, maxOutputTokens = 32_000, supportsVision = true,
                supportsReasoning = true, supportsTools = true, reasoningLevel = "AUTO",
                temperature = null, sortOrder = 0,
            ),
        )

        dao.upsertProfile(profile.copy(name = "改名", updatedAt = 2))

        assertEquals(listOf("m1"), dao.getModelsForProfile("p1").map { it.id })
    }
}
