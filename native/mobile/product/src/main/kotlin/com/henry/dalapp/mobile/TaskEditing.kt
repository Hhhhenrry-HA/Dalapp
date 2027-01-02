package com.henry.dalapp.mobile

import com.henry.dalapp.contract.resident.WireTaskDraft
import com.henry.dalapp.contract.resident.WireTaskPreview

internal fun WireTaskDraft.preview() = WireTaskPreview.read(
    NativeBinding.taskEditor(wire().toString().encodeToByteArray()).json()
)
