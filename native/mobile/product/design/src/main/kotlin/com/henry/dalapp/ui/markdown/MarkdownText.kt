package com.henry.dalapp.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.sp
import com.henry.dalapp.ui.theme.LocalCodeColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 聊天回复的 Markdown 渲染。解析结果按文本缓存，流式输出时每次增量重解析。 */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val blocks = remember(markdown) { MarkdownParser.parse(markdown) }
    SelectionContainer(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (block in blocks) MdBlockView(block, color)
        }
    }
}

@Composable
private fun MdBlockView(block: MdBlock, color: Color) {
    val typo = MaterialTheme.typography
    when (block) {
        is MdBlock.Heading -> InlineText(
            block.text,
            when (block.level) {
                1 -> typo.titleLarge
                2 -> typo.titleMedium
                else -> typo.titleSmall
            }.copy(fontWeight = FontWeight.SemiBold),
            color,
        )

        is MdBlock.Paragraph -> InlineText(block.text, typo.bodyLarge, color)
        is MdBlock.CodeBlock -> CodeBlockView(block)
        is MdBlock.Quote -> Box {
            // Match the laid-out height: a table can wrap differently at the actual viewport width.
            Row(Modifier.matchParentSize()) {
                Box(
                    Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
            }
            Column(Modifier.padding(start = 13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (b in block.blocks) MdBlockView(b, MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            block.items.forEachIndexed { idx, item ->
                Row {
                    val marker = when {
                        item.checked == true -> "☑"
                        item.checked == false -> "☐"
                        block.ordered -> "${block.start + idx}."
                        else -> "•"
                    }
                    Text(marker, style = typo.bodyLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.widthIn(min = 20.dp))
                    Spacer(Modifier.width(4.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        InlineText(item.text, typo.bodyLarge, color)
                        for (child in item.children) MdBlockView(child, color)
                    }
                }
            }
        }

        is MdBlock.Table -> TableView(block, color)
        MdBlock.Rule -> HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun InlineText(text: String, style: TextStyle, color: Color) {
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHighest
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(text, codeBg, linkColor) { buildInline(text, codeBg, linkColor) }
    Text(annotated, style = style, color = color)
}

private fun buildInline(text: String, codeBg: Color, linkColor: Color): AnnotatedString = buildAnnotatedString {
    for (span in MarkdownParser.parseInline(text)) {
        val style = SpanStyle(
            fontWeight = if (span.bold) FontWeight.Bold else null,
            fontStyle = if (span.italic) FontStyle.Italic else null,
            textDecoration = if (span.strike) TextDecoration.LineThrough else null,
            fontFamily = if (span.code) FontFamily.Monospace else null,
            background = if (span.code) codeBg else Color.Unspecified,
        )
        val url = span.url
        if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
            withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)))) {
                withStyle(style) { append(span.text) }
            }
        } else {
            withStyle(style) { append(span.text) }
        }
    }
}

internal class CopyFeedbackState(private val scope: CoroutineScope) {
    var copied by mutableStateOf(false)
        private set
    private var reset: Job? = null

    fun copy(write: () -> Unit) {
        write()
        reset?.cancel()
        copied = true
        reset = scope.launch {
            delay(1_500L)
            copied = false
        }
    }
}

/** Every click writes again, including while the acknowledgement is visible. */
@Composable
fun CopyFeedback(text: String, content: @Composable (copied: Boolean, copy: () -> Unit) -> Unit) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val state = remember(text) { CopyFeedbackState(scope) }
    content(state.copied) { state.copy { clipboard.setText(AnnotatedString(text)) } }
}

@Composable
private fun CodeBlockView(block: MdBlock.CodeBlock) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text(
                    block.language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                CopyFeedback(block.code) { copied, copy ->
                    TextButton(onClick = copy) {
                        Text(if (copied) "已复制" else "复制", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            val codeColors = LocalCodeColors.current
            val highlighted = remember(block.code, block.language, codeColors) { CodeHighlighter.highlight(block.code, block.language, codeColors) }
            Text(
                highlighted,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                softWrap = false,
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun TableView(block: MdBlock.Table, color: Color) {
    val typo = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val rows = remember(block) { listOf(block.header) + block.rows }
    val columnCount = block.header.size
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerLow,
    ) {
        Layout(
            // Scroll removes the maximum width but preserves the viewport as the minimum.
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            content = {
                Box(Modifier.background(colors.surfaceContainerHigh))
                rows.forEachIndexed { r, row ->
                    row.forEach { cell ->
                        Box(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            InlineText(cell, if (r == 0) typo.labelLarge else typo.bodyMedium, color)
                        }
                    }
                }
                repeat(rows.lastIndex) { HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f)) }
            },
        ) { measurables, constraints ->
            val preferred = IntArray(columnCount)
            repeat(rows.size * columnCount) { index ->
                val column = index % columnCount
                preferred[column] = maxOf(preferred[column], measurables[index + 1].maxIntrinsicWidth(Constraints.Infinity))
            }
            // Keep at least a few words of prose visible per column before requiring a swipe.
            val readableWidth = 64.sp.roundToPx() + 2 * 10.dp.roundToPx()
            val viewport = constraints.minWidth.takeIf { it > 0 } ?: preferred.sum()
            val widths = markdownTableColumnWidths(preferred, viewport, readableWidth)
            val tableWidth = maxOf(widths.sum(), constraints.minWidth)
            val cells = List(rows.size * columnCount) { index ->
                measurables[index + 1].measure(Constraints.fixedWidth(widths[index % columnCount]))
            }
            val heights = IntArray(rows.size)
            cells.forEachIndexed { index, cell -> heights[index / columnCount] = maxOf(heights[index / columnCount], cell.height) }
            val header = measurables.first().measure(Constraints.fixed(tableWidth, heights.first()))
            val dividers = measurables.drop(cells.size + 1).map { it.measure(Constraints.fixedWidth(tableWidth)) }
            layout(tableWidth, heights.sum() + dividers.sumOf { it.height }) {
                header.placeRelative(0, 0)
                var y = 0
                for (r in rows.indices) {
                    var x = 0
                    for (column in widths.indices) {
                        cells[r * columnCount + column].placeRelative(x, y)
                        x += widths[column]
                    }
                    y += heights[r]
                    dividers.getOrNull(r)?.let { divider ->
                        divider.placeRelative(0, y)
                        y += divider.height
                    }
                }
            }
        }
    }
}
