package com.henry.dalapp

/** State for the main document only. DSH owns synchronization and delivery. */
internal sealed interface DeviceDocumentState {
    data object Loading : DeviceDocumentState
    data object Displayed : DeviceDocumentState
    data class Failed(val status: Int) : DeviceDocumentState
    data object RendererGone : DeviceDocumentState
}
