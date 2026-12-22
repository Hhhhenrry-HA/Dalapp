package com.henry.dalapp.feature.chat.browser

import kotlinx.serialization.json.JsonPrimitive

internal const val CHART_BASE_URL = "https://appassets.androidplatform.net/"
private const val CHART_ASSET_ROOT = "${CHART_BASE_URL}assets/dalapp-browser/"
internal const val MERMAID_SCRIPT_URL = "${CHART_ASSET_ROOT}mermaid-13.0.0.min.js"
internal const val ECHARTS_SCRIPT_URL = "${CHART_ASSET_ROOT}echarts-6.1.0.min.js"

internal fun chartHtml(kind: String, source: String): String {
    val scriptUrl = when (kind) {
        "mermaid" -> MERMAID_SCRIPT_URL
        "echarts" -> ECHARTS_SCRIPT_URL
        else -> throw IllegalArgumentException("Unsupported chart kind: $kind")
    }
    // A JSON literal is not safe in an HTML script until HTML delimiters are escaped.
    val literal = JsonPrimitive(source).toString()
        .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
        .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    val render = when (kind) {
        "mermaid" -> """
            mermaid.initialize({ startOnLoad: false, securityLevel: 'strict' });
            const { svg } = await mermaid.render('dalapp-diagram', source);
            chart.innerHTML = svg;
        """.trimIndent()
        else -> """
            const option = JSON.parse(source);
            if (!option || typeof option !== 'object' || Array.isArray(option)) {
                throw new Error('ECharts source must be a JSON option object');
            }
            const instance = echarts.init(chart, null, { renderer: 'svg' });
            instance.setOption({ ...option, animation: false });
        """.trimIndent()
    }
    return """
        <!doctype html>
        <html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-dalapp-chart' $scriptUrl; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
        <style>body{margin:0;background:white}#chart{box-sizing:border-box;padding:12px;min-height:100vh}
        #chart.echarts{height:100vh}#chart>svg{display:block;max-width:100%;height:auto}</style>
        </head><body data-dalapp-chart="pending"><div id="chart" class="$kind"></div>
        <script src="$scriptUrl"></script>
        <script nonce="dalapp-chart">
        (async () => {
            const source = $literal;
            const chart = document.getElementById('chart');
            try {
                $render
                document.body.dataset.dalappChart = 'ready';
            } catch (_) {
                document.body.dataset.dalappChart = 'error';
            }
        })();
        </script></body></html>
    """.trimIndent()
}
