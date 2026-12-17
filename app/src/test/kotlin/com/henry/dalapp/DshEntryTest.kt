package com.henry.dalapp

import org.junit.Assert.assertEquals
import org.junit.Test

class DshEntryTest {
    private val office = WebDevice("Office", "https://office.example/")

    private fun checkEntry(book: DeviceBook, imports: List<WebDevice>, expectedLabel: Int, action: String) {
        val opened = mutableListOf<String>()
        val entry = book.dshEntry(imports, login = { opened += "login" }, switch = { opened += "list" })
        assertEquals(expectedLabel, entry.label)
        entry.open()
        assertEquals(listOf(action), opened)
    }

    @Test fun firstLoginSkipsTheEmptyDeviceList() {
        checkEntry(DeviceBook(), emptyList(), R.string.web_sign_in_dsh, "login")
    }

    @Test fun savedDeviceRemainsSelectableFromLocalChat() {
        checkEntry(DeviceBook(devices = listOf(office)), emptyList(), R.string.web_switch_dsh, "list")
    }

    @Test fun importedConnectionsAreReachableBeforeSavingANewDevice() {
        checkEntry(DeviceBook(), listOf(office), R.string.web_switch_dsh, "list")
    }
}
