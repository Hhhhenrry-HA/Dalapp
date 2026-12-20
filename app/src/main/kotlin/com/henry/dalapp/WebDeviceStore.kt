package com.henry.dalapp

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
internal data class WebDevice(
    val name: String, val root: String,
    val maintenance: Maintenance? = null,
    val catalog: String? = null,
    val pendingInstall: String? = null,
    val dismissedCompatibility: String? = null,
)

// A decision applies to this device and this exact catalog, not to arbitrary replacement sources.
@Serializable
internal data class Maintenance(val source: String, val allowed: Boolean, val removed: Set<String> = emptySet())

@Serializable
internal data class DeviceBook(
    val devices: List<WebDevice> = emptyList(),
    val activeRoot: String? = null,
)

private val Context.webDevicePreferences by preferencesDataStore(name = "web_devices")
private val deviceBookKey = stringPreferencesKey("book")

internal class WebDeviceStore(private val preferences: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.webDevicePreferences)

    val book: Flow<DeviceBook> = preferences.data.map { it.deviceBook() }

    suspend fun open(device: WebDevice) {
        val root = normalizedDeviceRoot(device.root)
        val entry = WebDevice(normalizedDeviceName(device.name), root)
        update { current ->
            val device = current.devices.find { it.root == root }?.copy(name = entry.name) ?: entry
            DeviceBook(listOf(device) + current.devices.filterNot { it.root == root }, root)
        }
    }

    suspend fun changeDevice(root: String, change: (WebDevice) -> WebDevice) = update { book ->
        book.copy(devices = book.devices.map { if (it.root == root) change(it) else it })
    }

    suspend fun rename(root: String, name: String) {
        val key = normalizedDeviceRoot(root)
        val alias = normalizedDeviceName(name)
        update { current ->
            current.copy(devices = current.devices.map { if (it.root == key) it.copy(name = alias) else it })
        }
    }

    suspend fun remove(root: String) {
        val key = normalizedDeviceRoot(root)
        update { current ->
            DeviceBook(current.devices.filterNot { it.root == key }, current.activeRoot?.takeUnless { it == key })
        }
    }

    suspend fun leave() = update { it.copy(activeRoot = null) }

    private suspend fun update(transform: (DeviceBook) -> DeviceBook) {
        preferences.edit { snapshot ->
            val current = snapshot.deviceBook()
            val updated = transform(current)
            if (updated != current) snapshot[deviceBookKey] = Json.encodeToString(updated)
        }
    }
}

private fun Preferences.deviceBook(): DeviceBook {
    val stored = this[deviceBookKey] ?: return DeviceBook()
    return try {
        Json.decodeFromString<DeviceBook>(stored)
    } catch (_: SerializationException) {
        // Both opening and editing stop here; an unreadable file is not an empty device list.
        throw IOException("Cannot read the DSH device list")
    }
}

private fun normalizedDeviceRoot(root: String): String {
    require('?' !in root) { "Device addresses must not contain a query" }
    return requireNotNull(WebLaunch.parse(root)) { "Invalid device address" }.root
}

internal fun validDeviceName(name: String): Boolean =
    name.trim().length in 1..40 && name.none { char ->
        char in "?=#%&/\\@" || char.isISOControl() || when (char.category) {
            CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR -> true
            else -> false
        }
    }

private fun normalizedDeviceName(name: String): String {
    require(validDeviceName(name)) { "Invalid device name" }
    return name.trim()
}
