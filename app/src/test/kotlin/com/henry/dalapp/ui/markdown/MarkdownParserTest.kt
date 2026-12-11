package com.henry.dalapp.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 保护聊天回复的 Markdown 结构识别（代码块不被误解析、流式未闭合仍可渲染）。 */
class MarkdownParserTest {

    @Test
    fun recognisesCoreBlockTypes() {
        val blocks = MarkdownParser.parse(
            """
            # Title

            Para **bold** line
            continues

            - a
            - [x] done

            1. one
            2. two

            > quoted

            | h1 | h2 |
            |----|----|
            | c1 | c2 |

            ---
            """.trimIndent(),
        )
        assertEquals(MdBlock.Heading(1, "Title"), blocks[0])
        assertEquals(MdBlock.Paragraph("Para **bold** line\ncontinues"), blocks[1])
        val bullets = blocks[2] as MdBlock.ListBlock
        assertEquals(false, bullets.ordered)
        assertEquals(true, bullets.items[1].checked)
        val ordered = blocks[3] as MdBlock.ListBlock
        assertTrue(ordered.ordered)
        assertEquals(listOf("one", "two"), ordered.items.map { it.text })
        assertTrue(blocks[4] is MdBlock.Quote)
        assertEquals(MdBlock.Table(listOf("h1", "h2"), listOf(listOf("c1", "c2"))), blocks[5])
        assertEquals(MdBlock.Rule, blocks[6])
    }

    @Test
    fun codeFenceContentIsVerbatimAndUnclosedFenceRunsToEnd() {
        val closed = MarkdownParser.parse("```kotlin\n# not heading\n- not list\n```\nafter")
        assertEquals(MdBlock.CodeBlock("kotlin", "# not heading\n- not list"), closed[0])
        assertEquals(MdBlock.Paragraph("after"), closed[1])

        val streaming = MarkdownParser.parse("text\n```py\nprint(1)")
        assertEquals(MdBlock.CodeBlock("py", "print(1)"), streaming[1])
    }

    @Test
    fun nestedListBecomesChildOfItem() {
        val list = MarkdownParser.parse("- parent\n  - child\n- sibling").single() as MdBlock.ListBlock
        assertEquals(listOf("parent", "sibling"), list.items.map { it.text })
        val child = list.items[0].children.single() as MdBlock.ListBlock
        assertEquals("child", child.items.single().text)
    }

    @Test
    fun inlineStylesLinksAndCode() {
        val spans = MarkdownParser.parseInline("a **b *c*** `x*y*` [site](https://e.com) https://f.org.")
        assertTrue(spans.any { it.text == "b " && it.bold && !it.italic })
        assertTrue(spans.any { it.text == "c" && it.bold && it.italic })
        assertTrue(spans.any { it.text == "x*y*" && it.code })
        assertTrue(spans.any { it.text == "site" && it.url == "https://e.com" })
        assertTrue(spans.any { it.text == "https://f.org" && it.url == "https://f.org" })
    }

    @Test
    fun snakeCaseIdentifiersAreNotItalicised() {
        val spans = MarkdownParser.parseInline("call my_var_name now")
        assertEquals(listOf("call my_var_name now"), spans.map { it.text })
    }
}
