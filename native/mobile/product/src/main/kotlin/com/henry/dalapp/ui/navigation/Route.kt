package com.henry.dalapp.ui.navigation

import com.henry.dalapp.contract.resident.WireTaskLink
import com.henry.dalapp.contract.resident.WireWorkHead
import com.henry.dalapp.mobile.ChatLocation

internal sealed interface Route {
    data object Messages : Route
    data object Contacts : Route
    data object Me : Route
    data class Chat(val id: String, val thread: WireWorkHead? = null, val search: Boolean = false, val hit: ChatLocation? = null) : Route
    data class Contact(val id: String) : Route
    data class Hosted(val address: String) : Route
    data class Persona(val id: String?) : Route
    data class Search(val id: String? = null) : Route
    data class Workspace(val id: String, val source: Chat? = null) : Route
    data class Presets(val id: String?) : Route
    data class Tasks(val assistantId: String? = null, val link: WireTaskLink? = null) : Route
    data class PrivateMemory(val id: String) : Route
    data class Skills(val source: Chat? = null) : Route
    data class Group(val room: Long?, val hit: Long? = null) : Route
    data object MyProfile : Route
    data object SharedMemory : Route
    data object Environments : Route
    data object Dsh : Route
    data class DshNotice(val deviceKey: String) : Route
    data object Ssh : Route
    data object Family : Route
    data object Network : Route
    data object BrowserSettings : Route
    data object ImageGeneration : Route
    data object WebSearch : Route
    data object Mcp : Route
    data object CompactionSettings : Route
    data object Appearance : Route
    data object Diagnostics : Route
    data object Speech : Route
    data object DeliverResponse : Route
    data object Settings : Route
    data object TaskAlerts : Route
    data object System : Route
    data object Backup : Route
    data object About : Route
}
