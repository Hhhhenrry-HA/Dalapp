package com.henry.dalapp

import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.ResidentJson
import com.henry.dalapp.ui.theme.DalappTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

private object NoVibration : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}

@Composable
internal fun PhoneTheme(
    resident: AndroidResident,
    content: @Composable (AppSettings?, ((AppSettings) -> AppSettings) -> Unit) -> Unit
) {
    val context = LocalContext.current
    var shown by remember(resident) { mutableStateOf<AppSettings?>(null) }
    val edits = remember(resident) { Channel<AppSettings>(Channel.CONFLATED) }
    LaunchedEffect(resident) {
        fun report() = Toast.makeText(context, R.string.profile_appearance_failed, Toast.LENGTH_LONG).show()
        var saved = try {
            resident.read {
                val row = command("display_settings")
                if (row == JsonNull) AppSettings() else Json.decodeFromJsonElement<AppSettings>(row)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { report(); return@LaunchedEffect }
        shown = saved
        for (next in edits) {
            if (next == saved) continue
            try {
                resident.read {
                    command("set_display_settings") { put("value", ResidentJson.encodeToJsonElement(next)) }
                }
                saved = next
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (shown == next) shown = saved
                report()
            }
        }
    }
    val style = shown ?: AppSettings()
    val haptic = if (style.hapticFeedback) LocalHapticFeedback.current else NoVibration
    DalappTheme(style.themeMode, style.dynamicColor, style.amoledDark, style.staticPalette, style.fontScale) {
        CompositionLocalProvider(LocalHapticFeedback provides haptic) {
            content(shown) { edit ->
                val next = edit(checkNotNull(shown))
                shown = next
                edits.trySend(next).getOrThrow()
            }
        }
    }
}
