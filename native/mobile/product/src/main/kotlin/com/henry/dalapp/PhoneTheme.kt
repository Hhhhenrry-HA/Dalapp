package com.henry.dalapp

import com.henry.dalapp.contract.resident.*

import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import com.henry.dalapp.mobile.*
import com.henry.dalapp.model.StaticPalette
import com.henry.dalapp.model.ThemeMode
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.ui.theme.DalappTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonNull

private fun WireDisplay.settings() = AppSettings(
    themeMode = ThemeMode.valueOf(theme_mode),
    dynamicColor = dynamic_color,
    amoledDark = amoled_dark,
    staticPalette = StaticPalette.valueOf(static_palette),
    fontScale = font_scale,
    hapticFeedback = haptic_feedback,
)

private fun AppSettings.wire() = WireDisplay(
    theme_mode = themeMode.name,
    dynamic_color = dynamicColor,
    amoled_dark = amoledDark,
    static_palette = staticPalette.name,
    font_scale = fontScale,
    haptic_feedback = hapticFeedback,
)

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
                val row = command(Command.DisplaySettings)
                if (row == JsonNull) AppSettings() else WireDisplay.read(row).settings()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { report(); return@LaunchedEffect }
        shown = saved
        for (next in edits) {
            if (next == saved) continue
            try {
                resident.read {
                    command(Command.SetDisplaySettings(next.wire()))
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
