package com.henry.dalapp

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// DataStore selects its atomic file replacement by Android API level; exercise the supported API.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WebDeviceStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun reopeningMovesOneCanonicalEntryToFrontAndRestoresItFromDisk() = runBlocking {
        val file = bookFile()
        val office = WebDevice("工作电脑", "https://example.org/")
        val home = WebDevice("家里", "https://home.example.org:8443/")
        withStore(file) { store ->
            assertEquals(DeviceBook(), store.book.first())
            store.open(WebDevice("旧设备名", "https://example.org"))
            store.open(home)
            store.open(WebDevice(" 工作电脑 ", " HTTPS://EXAMPLE.ORG:443 "))
        }
        withStore(file) { store ->
            assertEquals(DeviceBook(listOf(office, home), office.root), store.book.first())
        }
    }

    @Test fun renamePreservesOrderAndLeaveOnlyClearsActiveEvenAfterRestart() = runBlocking {
        val file = bookFile()
        val office = WebDevice("工作电脑", "https://office.example.org/")
        val home = WebDevice("家里", "https://home.example.org/")
        val renamed = office.copy(name = "新名字")
        withStore(file) { store ->
            store.open(office)
            store.open(home)
            store.rename("https://OFFICE.example.org:443", " 新名字 ")
            assertEquals(DeviceBook(listOf(home, renamed), home.root), store.book.first())
            store.leave()
        }
        withStore(file) { store ->
            assertEquals(DeviceBook(listOf(home, renamed)), store.book.first())
        }
    }

    @Test fun removingCurrentDeviceDoesNotActivateAnotherOne() = runBlocking {
        withStore(bookFile()) { store ->
            val office = WebDevice("工作电脑", "https://office.example.org/")
            val home = WebDevice("家里", "https://home.example.org/")
            val other = WebDevice("备用", "https://other.example.org/")
            store.open(office)
            store.open(other)
            store.open(home)
            store.remove("https://other.example.org")
            assertEquals(DeviceBook(listOf(home, office), home.root), store.book.first())
            store.remove("https://home.example.org")
            assertEquals(DeviceBook(listOf(office)), store.book.first())
        }
    }

    @Test fun rejectsQueriesUntrustedAddressesAndUnsafeNamesWithoutChangingBook() = runBlocking {
        val file = bookFile()
        val office = WebDevice("工作电脑", "https://example.org/")
        withStore(file) { store ->
            store.open(office)
            for (root in listOf(
                "https://example.org/?token=not-persisted", "https://example.org/?", "https://example.org/#fragment",
                "https://user@example.org/", "https://example.org/sub/", "http://example.org/", "http://127.0.0.1:47812/",
            )) {
                assertTrue(runCatching { store.open(office.copy(root = root)) }.exceptionOrNull() is IllegalArgumentException)
            }
            for (name in listOf(
                " ", "a".repeat(41), "工作电脑\u0000", "工作\u202E电脑", "token=not-persisted",
                "https://example.org/?token=not-persisted",
            )) {
                assertTrue(runCatching { store.open(office.copy(name = name)) }.exceptionOrNull() is IllegalArgumentException)
                assertTrue(runCatching { store.rename(office.root, name) }.exceptionOrNull() is IllegalArgumentException)
            }
        }
        withStore(file) { store ->
            assertEquals(DeviceBook(listOf(office), office.root), store.book.first())
        }
    }

    @Test fun simulatorAccessIsDebugOnly() = runBlocking {
        val file = bookFile()
        val simulator = WebDevice("本机测试服务", "http://127.0.0.1:47811/")
        val catalog = "http://127.0.0.1:47812/catalog.json"
        if (!BuildConfig.DEBUG) {
            assertEquals(null, WebLaunch.parse(simulator.root + "?token=x"))
            assertEquals(null, AddonSource.validate(catalog, simulator.root))
            return@runBlocking
        }
        assertEquals(catalog, AddonSource.validate(catalog, simulator.root).toString())
        withStore(file) { it.open(simulator) }
        withStore(file) { assertEquals(DeviceBook(listOf(simulator), simulator.root), it.book.first()) }
    }

    @Test fun exposesPersistenceFailuresWithoutPublishingUncommittedState() = runBlocking {
        val failure = IOException()
        val preferences = object : DataStore<Preferences> {
            override val data = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                transform(emptyPreferences())
                throw failure
            }
        }
        val store = WebDeviceStore(preferences)
        val error = runCatching { store.open(WebDevice("工作电脑", "https://example.org/")) }.exceptionOrNull()
        assertSame(failure, error)
        assertEquals(DeviceBook(), store.book.first())
    }

    @Test fun setupBelongsToTheOriginAndEndsWithDeviceRemoval() = runBlocking {
        val office = WebDevice("办公", "https://work.example.org/")
        val home = WebDevice("家里", "https://home.example.org/")
        val file = bookFile()
        withStore(file) { store ->
            store.open(office)
            store.changeDevice(office.root) { it.copy(maintenance = Maintenance("https://example.org/catalog.json", true), pendingInstall = "one") }
            store.open(home)
        }
        withStore(file) { store ->
            store.open(office)
            assertEquals(listOf(office.copy(maintenance = Maintenance("https://example.org/catalog.json", true), pendingInstall = "one"), home), store.book.first().devices)
            store.remove(office.root)
            store.open(office)
            assertEquals(listOf(office,home),store.book.first().devices)
        }
    }

    @Test fun rejectsUnsupportedBookWithoutReplacingSavedBytes() = runBlocking {
        val file = bookFile()
        val root = "https://office.example.org/"
        val unsupported = """{"devices":[{"name":"旧设备","root":"$root","offered":true}],"activeRoot":"$root"}"""
        withPreferences(file) { preferences ->
            preferences.edit { it[stringPreferencesKey("book")] = unsupported }
        }
        val original = file.readBytes()
        withStore(file) { store ->
            assertTrue(runCatching { store.book.first() }.exceptionOrNull() is IOException)
            assertTrue(runCatching { store.open(WebDevice("新设备", "https://example.org/")) }.exceptionOrNull() is IOException)
        }
        assertTrue(original.contentEquals(file.readBytes()))
    }

    private fun bookFile(): File = temporaryFolder.root.resolve("devices.preferences_pb")

    private suspend fun withStore(file: File, block: suspend (WebDeviceStore) -> Unit) =
        withPreferences(file) { block(WebDeviceStore(it)) }

    private suspend fun withPreferences(file: File, block: suspend (DataStore<Preferences>) -> Unit) {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.IO + job)
        val preferences = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            block(preferences)
        } finally {
            job.cancelAndJoin()
        }
    }
}
