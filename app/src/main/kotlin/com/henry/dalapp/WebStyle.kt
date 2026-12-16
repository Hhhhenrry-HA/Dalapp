package com.henry.dalapp

import android.webkit.WebView
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import org.json.JSONObject

/** Static touch styles and Compose color roles only. No WebView bridge or persisted Web settings. */
@Composable
internal fun rememberWebStyle(): String {
    val resources = LocalContext.current.resources
    val touch = remember(resources) {
        resources.openRawResource(R.raw.dsh_touch).bufferedReader().use { it.readText() } +
            resources.openRawResource(R.raw.dsh_theme).bufferedReader().use { it.readText() }
    }
    val controls = remember(resources) {
        resources.openRawResource(R.raw.dsh_controls).bufferedReader().use { it.readText() }
    }
    val palette = MaterialTheme.colorScheme
    val scale = LocalDensity.current.fontScale
    return remember(touch, controls, palette, scale) {
        fun Color.css() = "#" + (toArgb() and 0xffffff).toString(16).padStart(6, '0')
        val roles = with(palette) {
            """
            :root {
              --dalapp-bg: ${surface.css()}; --dalapp-panel: ${surfaceContainer.css()};
              --dalapp-raised: ${surfaceContainerHigh.css()}; --dalapp-fg: ${onSurface.css()};
              --dalapp-subtle: ${onSurfaceVariant.css()}; --dalapp-outline: ${outlineVariant.css()};
              --dalapp-send: ${primary.css()}; --dalapp-on-send: ${onPrimary.css()};
              --dalapp-user: ${secondaryContainer.css()}; --dalapp-on-user: ${onSecondaryContainer.css()};
              --dalapp-text: ${16 * scale}px;
              color-scheme: ${if (surface.luminance() < 0.5f) "dark" else "light"};
            }
            """.trimIndent()
        }
        // Scope the sheet to DSH's application. CSS selectors also cover sessions mounted after page load.
        """(() => {
            if (!window.__DSH_BOOT__) return;
            let sheet = document.getElementById('dalapp-android-style');
            if (!sheet) {
              sheet = document.createElement('style');
              sheet.id = 'dalapp-android-style';
              document.head.appendChild(sheet);
              const label = ${JSONObject.quote(resources.getString(R.string.web_options))};
              const sending = ${JSONObject.quote(resources.getString(R.string.web_sending))};
              const hint = ${JSONObject.quote(resources.getString(R.string.web_message))};
              $controls
            }
            sheet.textContent = ${JSONObject.quote(roles + touch)};
        })()"""
    }
}

internal fun WebView.applyWebStyle(root: String, style: String) {
    if (url?.substringBefore('#') == root) evaluateJavascript(style, null)
}
