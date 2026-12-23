package com.henry.dalapp.storage

import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.henry.dalapp.model.StaticPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Protects the one-time switch of earlier installs to the warm static theme. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WarmThemeUpgradeTest {
    @get:Rule val folder = TemporaryFolder()

    /** Each open owns its scope; cancelling it releases the file so the next open re-reads disk, like a restart. */
    private suspend fun <T> open(
        file: File, migrations: List<DataMigration<Preferences>>, block: suspend (DataStore<Preferences>) -> T,
    ): T {
        val job = Job()
        try {
            return block(PreferenceDataStoreFactory.create(migrations = migrations, scope = CoroutineScope(job + Dispatchers.IO)) { file })
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun preferences(store: DataStore<Preferences>) = AppPreferencesStore(store, ProviderPreferences({ it }, { it }))

    @Test
    fun earlierInstallLeavesWallpaperColorOnceAndKeepsLaterManualChoice() = runBlocking {
        val file = folder.root.resolve("prefs.preferences_pb")
        // Frozen v0.0.25 shape: no version key; every settings save wrote the theme fields explicitly.
        open(file, emptyList()) { legacy ->
            legacy.edit {
                it[booleanPreferencesKey("dynamic_color")] = true
                it[stringPreferencesKey("static_palette")] = StaticPalette.ROSE_QUARTZ.name
                it[booleanPreferencesKey("send_on_enter")] = true
            }
        }

        val upgraded = open(file, listOf(WarmThemeUpgrade)) { store ->
            val prefs = preferences(store)
            prefs.settings.first().also { prefs.update { s -> s.copy(dynamicColor = true) } }
        }
        assertFalse(upgraded.dynamicColor)
        assertEquals(StaticPalette.SLATE_BLUE, upgraded.staticPalette)
        assertTrue(upgraded.sendOnEnter)

        val reopened = open(file, listOf(WarmThemeUpgrade)) { preferences(it).settings.first() }
        assertTrue("The upgrade must not undo a later manual choice", reopened.dynamicColor)
    }
}
