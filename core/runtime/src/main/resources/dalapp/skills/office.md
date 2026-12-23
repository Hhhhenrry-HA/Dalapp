---
name: 办公文件处理与交付
description: 编辑 PPT、Word 和 Excel，核对文字、排版和数据，交付可继续修改的文件。
enabled: true
---

# Office files

## Which file?

A chat attachment and a workspace file are different copies. For a new attachment, list the files with `read_turn_attachment` and copy the selected id with `import_attachment`. For a follow-up, start from the last successful `present` path unless the user chose another version. Keep each revision under a new filename. A file in another workspace needs separate permission to transfer.

## Editing an existing file

Use `read_office` on the requested pages. Match the target by its text and location, then use `edit_office` with the page, id and exact text as `expected`. Combine edits to one item. An unexpected text value means the source needs another look.

- PowerPoint: page numbers follow presentation order. Prefer the title placeholder when the user refers to the slide title. Shorten text before shrinking type. Compare the edges of neighboring shapes when changing bounds. Charts, groups and images can occupy space even when they have no text. A layout sketch, when available, shows approximate bounds, not actual PowerPoint rendering.
- Word: pages here are batches of paragraphs, not printed pages. Preserve paragraph boundaries and any formatting the user wants to keep. Check nearby paragraphs for context.
- Excel: identify cells by sheet and address. Check the stored type before changing a number or a label. A formula's cached value may be stale; changing an input is not a recalculation.

## When a script is needed

For creation, charts or changes outside the native editor, check the tools on the current device. On a Linux host with `workspace_runtime`, inspect installed software first. For missing Office libraries request `prepare_office` and use the reported Python path. Use python-pptx, python-docx or openpyxl for the matching format. For text tables and calculations, `run_javascript` can process a phone workspace file when offered.

## What is ready to send?

Reopen the saved file. Compare the changed content, chart data or formulas with the request and check material the user wanted preserved. Review changed slides for overlap, overflow and cropping. When rendering, PDF conversion or calculation needs an application such as LibreOffice, check its availability on the authorized device. Distinguish structural checks, layout estimates and actual rendering in the report.

Use `present` for each checked final file. A path in a reply does not attach the file. A failed command or missing output needs resolution before claiming delivery.
