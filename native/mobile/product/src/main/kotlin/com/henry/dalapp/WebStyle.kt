package com.henry.dalapp

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import org.json.JSONObject

/** Static touch styles and Compose color roles only. No WebView bridge or persisted Web settings. */
@Composable
internal fun rememberWebStyle(root: String): String {
    val resources = LocalContext.current.resources
    val touch = remember(resources) {
        resources.openRawResource(R.raw.dsh_touch).bufferedReader().use { it.readText() } +
            resources.openRawResource(R.raw.dsh_theme).bufferedReader().use { it.readText() }
    }
    val controls = remember(resources) {
        resources.openRawResource(R.raw.dsh_controls).bufferedReader().use { it.readText() }
    }
    val palette = MaterialTheme.colorScheme
    // WebView already scales CSS text with the system font size, including the chat stylesheet.
    return remember(root, touch, controls, palette) {
        fun Color.css() = "#" + (toArgb() and 0xffffff).toString(16).padStart(6, '0')
        val roles = with(palette) {
            """
            :root {
              --dalapp-bg: ${surface.css()}; --dalapp-panel: ${surfaceContainer.css()};
              --dalapp-raised: ${surfaceContainerHigh.css()}; --dalapp-fg: ${onSurface.css()};
              --dalapp-subtle: ${onSurfaceVariant.css()}; --dalapp-outline: ${outlineVariant.css()};
              --dalapp-send: ${primary.css()}; --dalapp-on-send: ${onPrimary.css()};
              --dalapp-user: ${secondaryContainer.css()}; --dalapp-on-user: ${onSecondaryContainer.css()};
              color-scheme: ${if (surface.luminance() < 0.5f) "dark" else "light"};
            }
            """.trimIndent()
        }
        // Scope the sheet to DSH's application. CSS selectors also cover sessions mounted after page load.
        """(() => {
            if (window !== window.top || location.href.split("#")[0] !== ${JSONObject.quote(root)} || !window.__DSH_BOOT__) return;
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

// DSH views are in-page state, even when a workspace fills the screen. Use
// their own dismiss actions to preserve the current session and its open tabs.
internal fun closeWebLayer(root: String) = """(() => {
  if (window !== window.top || location.href.split("#")[0] !== ${JSONObject.quote(root)} || !window.__DSH_BOOT__) return false;
  const visible = el => el.getClientRects().length > 0 &&
    getComputedStyle(el).visibility === 'visible' && !el.closest('[inert], [hidden]');
  const click = (selector, root = document) => {
    const target = Array.from(root.querySelectorAll(selector)).find(el =>
      visible(el) && !el.closest('[aria-hidden="true"]') && !el.disabled);
    if (!target) return false;
    target.click();
    return true;
  };
  const layers = document.querySelectorAll('[role="dialog"], [role="menu"], [role="listbox"], [aria-modal="true"]');
  if (Array.from(layers).some(el => visible(el) && !el.closest('[aria-hidden="true"]') &&
    !el.matches('[data-shortcut-modal="sidebar"]'))) {
    (document.activeElement || document.body).dispatchEvent(new KeyboardEvent('keydown', {
      key: 'Escape', code: 'Escape', bubbles: true, cancelable: true
    }));
    return true;
  }
  const mask = document.querySelector('[data-sidebar-drawer]:not([data-sidebar-collapsed]) [data-sidebar-mask]');
  if (mask && visible(mask)) { mask.click(); return true; }
  if (click('[data-dockkit-float-active] [data-dockkit-float-close]')) return true;
  if (click('[data-dockkit-float] [data-dockkit-float-close]')) return true;
  if (click('[data-session-panel-toggle][aria-expanded="true"]')) return true;
  if (click('button[data-dalapp-options][aria-expanded="true"]')) return true;
  click('[data-sidebar-right-open] [data-sidebar-right-toggle]');
  // At the DSH session root, Back leaves the device and its composer in place.
  return true;
})()"""
