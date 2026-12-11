package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.export.ExportedDocument
import com.example.export.OfficeExportEngine
import com.example.model.ChatAttachmentMeta
import com.example.ui.theme.JetBrainsMonoFontFamily

sealed interface MessageSegment {
    data class MarkdownText(val text: String) : MessageSegment
    data class CodeBlock(val language: String, val code: String) : MessageSegment
    data class DisplayMath(val latex: String) : MessageSegment
    data class InlineImage(val index: Int?, val ref: String, val alt: String) : MessageSegment
}

sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data object Divider : MarkdownBlock
    data class Blockquote(val text: String) : MarkdownBlock
    data class ListItem(val marker: String, val indentLevel: Int, val text: String) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
}

data class DetectedExportModule(
    val label: String,
    val buildDocument: () -> ExportedDocument?
)

fun stripInlineImagePlaceholders(raw: String): String {
    if (raw.isEmpty()) return ""
    return raw
        .replace(Regex("(?m)^[ \\t]*!\\[[^\\]]*\\]\\(studio-image://\\d+\\)[ \\t]*\\n?"), "")
        .replace(Regex("!\\[[^\\]]*\\]\\(studio-image://\\d+\\)"), "")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()
}

fun parseMessageSegments(raw: String): List<MessageSegment> {
    if (raw.isEmpty()) return emptyList()
    val segments = mutableListOf<MessageSegment>()
    val fenceRegex = Regex("```([a-zA-Z0-9_+-]*)\\s*\\n([\\s\\S]*?)```")
    var cursor = 0
    for (match in fenceRegex.findAll(raw)) {
        if (match.range.first > cursor) {
            val before = raw.substring(cursor, match.range.first)
            appendNonCodeSegments(before, segments)
        }
        val lang = match.groupValues[1].trim().ifEmpty { "code" }
        val code = match.groupValues[2].trimEnd()
        segments += MessageSegment.CodeBlock(lang, code)
        cursor = match.range.last + 1
    }
    if (cursor < raw.length) {
        val tail = raw.substring(cursor)
        val openFence = Regex("(?m)^[ \\t]*```([a-zA-Z0-9_+-]*)\\s*\\n([\\s\\S]*)\$").find(tail)
        if (openFence != null) {
            if (openFence.range.first > 0) {
                appendNonCodeSegments(tail.substring(0, openFence.range.first), segments)
            }
            val lang = openFence.groupValues[1].trim().ifEmpty { "code" }
            val code = openFence.groupValues[2].trimEnd()
            segments += MessageSegment.CodeBlock(lang, code)
        } else {
            appendNonCodeSegments(tail, segments)
        }
    }
    return segments
}

private fun appendNonCodeSegments(rawText: String, out: MutableList<MessageSegment>) {
    if (rawText.isBlank()) return

    // Match standalone block-level $$...$$ / \[...\] or inline/extracted image markers in order
    val tokenRegex = Regex(
        "(?m)(?:^|\\n)[ \\t]*(?:\\$\\$([\\s\\S]+?)\\$\\$|\\\\\\[([\\s\\S]+?)\\\\\\])[ \\t]*(?=\\n|\$)" +
            "|!\\[([^\\]]*)\\]\\((studio-image://(\\d+)|https?://[^\\s)]+|data:image/[^\\s)]+)\\)"
    )

    var cursor = 0
    for (match in tokenRegex.findAll(rawText)) {
        if (match.range.first > cursor) {
            val textPart = rawText.substring(cursor, match.range.first).trim()
            if (textPart.isNotEmpty()) out += MessageSegment.MarkdownText(textPart)
        }
        val displayDollar = match.groupValues[1]
        val displayBracket = match.groupValues[2]
        val imageRef = match.groupValues[4]
        if (imageRef.isNotEmpty()) {
            val alt = match.groupValues[3].trim()
            val idx = match.groupValues[5].toIntOrNull()
            out += MessageSegment.InlineImage(index = idx, ref = imageRef, alt = alt)
        } else {
            val latex = (displayDollar.ifEmpty { displayBracket }).trim()
            if (latex.isNotEmpty()) {
                out += MessageSegment.DisplayMath(latex)
            }
        }
        cursor = match.range.last + 1
    }
    if (cursor < rawText.length) {
        val tail = rawText.substring(cursor).trim()
        if (tail.isNotEmpty()) out += MessageSegment.MarkdownText(tail)
    }
}

fun extractHtmlBuildArtifact(raw: String): String? {
    val segments = parseMessageSegments(raw)
    val htmlBlock = segments
        .filterIsInstance<MessageSegment.CodeBlock>()
        .lastOrNull { block ->
            val lang = block.language.lowercase()
            val body = block.code.trimStart().lowercase()
            lang == "html" || lang == "htm" || body.startsWith("<!doctype html") || body.startsWith("<html")
        }
    return htmlBlock?.code
}

fun detectExportableModules(raw: String): List<DetectedExportModule> {
    val modules = mutableListOf<DetectedExportModule>()

    Regex("\\[\\[SLIDES_START]]\\s*(\\{[\\s\\S]*?\\})\\s*\\[\\[SLIDES_END]]")
        .find(raw)?.groupValues?.getOrNull(1)?.let { json ->
            modules += DetectedExportModule("Экспорт .PPTX") { OfficeExportEngine.buildPptxFromJson(json) }
        }

    Regex("\\[\\[(?:EXCEL|XLSX|SHEET)_START]]\\s*(\\{[\\s\\S]*?\\})\\s*\\[\\[(?:EXCEL|XLSX|SHEET)_END]]")
        .find(raw)?.groupValues?.getOrNull(1)?.let { json ->
            modules += DetectedExportModule("Экспорт .XLSX") { OfficeExportEngine.buildXlsxFromJson(json) }
        }

    Regex("\\[\\[(?:WORD|DOC|DOCX)_START]]\\s*(\\{[\\s\\S]*?\\})\\s*\\[\\[(?:WORD|DOC|DOCX)_END]]")
        .find(raw)?.groupValues?.getOrNull(1)?.let { json ->
            modules += DetectedExportModule("Экспорт .DOCX") { OfficeExportEngine.buildWordFromJson(json) }
        }

    Regex("\\[\\[(?:CALENDAR|ICS)_START]]\\s*(\\{[\\s\\S]*?\\})\\s*\\[\\[(?:CALENDAR|ICS)_END]]")
        .find(raw)?.groupValues?.getOrNull(1)?.let { json ->
            modules += DetectedExportModule("Календарь .ICS") { OfficeExportEngine.buildCalendarIcsFromJson(json) }
        }

    Regex("\\[\\[(?:TASKS|CHECKLIST)_START]]\\s*(\\{[\\s\\S]*?\\})\\s*\\[\\[(?:TASKS|CHECKLIST)_END]]")
        .find(raw)?.groupValues?.getOrNull(1)?.let { json ->
            modules += DetectedExportModule("Чек-лист .MD") { OfficeExportEngine.buildTasksMarkdownFromJson(json) }
        }

    return modules
}

internal fun parseMarkdownBlocks(raw: String): List<MarkdownBlock> {
    val lines = raw.lines()
    val blocks = mutableListOf<MarkdownBlock>()
    var i = 0

    while (i < lines.size) {
        val rawLine = lines[i]
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) {
            i++
            continue
        }

        // Horizontal rule: ---, ***, ___
        if (isHorizontalRule(trimmed)) {
            blocks += MarkdownBlock.Divider
            i++
            continue
        }

        // Heading: # ... ####
        val headingMatch = Regex("^(#{1,4})\\s+(.+)$").find(trimmed)
        if (headingMatch != null) {
            blocks += MarkdownBlock.Heading(
                level = headingMatch.groupValues[1].length,
                text = headingMatch.groupValues[2].trim()
            )
            i++
            continue
        }

        // Markdown Table: header line + |---|---| separator line
        if (i + 1 < lines.size && isTableRow(trimmed) && isTableSeparator(lines[i + 1].trim())) {
            val headers = splitTableCells(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size && isTableRow(lines[i].trim())) {
                rows += splitTableCells(lines[i].trim())
                i++
            }
            blocks += MarkdownBlock.Table(headers = headers, rows = rows)
            continue
        }

        // Blockquote: > ...
        if (trimmed.startsWith(">")) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trim().startsWith(">")) {
                quoteLines += lines[i].trim().removePrefix(">").trimStart()
                i++
            }
            blocks += MarkdownBlock.Blockquote(quoteLines.joinToString("\n"))
            continue
        }

        // Unordered list: -, *, •
        val ulMatch = Regex("^([ \\t]*)(?:[-*•])\\s+(.+)$").find(rawLine)
        if (ulMatch != null) {
            val spaces = ulMatch.groupValues[1].replace("\t", "  ").length
            val indentLevel = (spaces / 2).coerceIn(0, 3)
            val bullet = if (indentLevel == 0) "•" else "◦"
            blocks += MarkdownBlock.ListItem(
                marker = bullet,
                indentLevel = indentLevel,
                text = ulMatch.groupValues[2].trim()
            )
            i++
            continue
        }

        // Ordered list: 1. or 1)
        val olMatch = Regex("^([ \\t]*)(\\d+[.)])\\s+(.+)$").find(rawLine)
        if (olMatch != null) {
            val spaces = olMatch.groupValues[1].replace("\t", "  ").length
            val indentLevel = (spaces / 2).coerceIn(0, 3)
            blocks += MarkdownBlock.ListItem(
                marker = olMatch.groupValues[2],
                indentLevel = indentLevel,
                text = olMatch.groupValues[3].trim()
            )
            i++
            continue
        }

        // Regular paragraph line
        blocks += MarkdownBlock.Paragraph(trimmed)
        i++
    }

    return blocks
}

private fun isHorizontalRule(line: String): Boolean {
    val compact = line.replace(" ", "")
    if (compact.length < 3) return false
    val first = compact[0]
    return (first == '-' || first == '*' || first == '_') && compact.all { it == first }
}

private fun isTableRow(line: String): Boolean =
    line.contains('|') && line.trim().let { it.startsWith("|") || it.count { c -> c == '|' } >= 2 }

private fun isTableSeparator(line: String): Boolean {
    if (!line.contains('|')) return false
    val cells = splitTableCells(line)
    return cells.isNotEmpty() && cells.all { cell ->
        val c = cell.trim().removePrefix(":").removeSuffix(":")
        c.length >= 2 && c.all { it == '-' }
    }
}

private fun splitTableCells(line: String): List<String> {
    var s = line.trim()
    if (s.startsWith("|")) s = s.drop(1)
    if (s.endsWith("|")) s = s.dropLast(1)
    return s.split('|').map { it.trim() }
}

@Composable
fun GeminiFormattedResponse(
    text: String,
    isError: Boolean,
    onCopyCode: (String) -> Unit,
    attachments: List<ChatAttachmentMeta> = emptyList(),
    onPreviewImage: ((PreviewImagePayload) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val segments = remember(text) { parseMessageSegments(text) }
    val imageAttachments = remember(attachments) { attachments.filter { it.isImage } }
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val inlineCodeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val accentColor = MaterialTheme.colorScheme.primary
    val textColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val mathColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface

    SelectionContainer(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(15.dp)) {
            if (segments.isEmpty() && text.isNotBlank()) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 31.sp),
                    color = textColor
                )
            } else {
                segments.forEach { segment ->
                    when (segment) {
                        is MessageSegment.MarkdownText -> {
                            val blocks = remember(segment.text) { parseMarkdownBlocks(segment.text) }
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                blocks.forEach { block ->
                                    MarkdownBlockView(
                                        block = block,
                                        textColor = textColor,
                                        inlineCodeBg = inlineCodeBg,
                                        accentColor = accentColor,
                                        mathColor = mathColor
                                    )
                                }
                            }
                        }

                        is MessageSegment.DisplayMath -> {
                            val formattedMath = remember(segment.latex, mathColor) {
                                LatexMathRenderer.toAnnotatedString(
                                    rawLatex = segment.latex,
                                    baseFontSize = 20.5.sp,
                                    mathColor = mathColor
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = 18.dp, vertical = 16.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        text = formattedMath,
                                        style = MaterialTheme.typography.bodyLarge.copy(
                                            fontSize = 20.5.sp,
                                            lineHeight = 33.sp,
                                            fontWeight = FontWeight.Medium
                                        ),
                                        color = mathColor
                                    )
                                }
                            }
                        }

                        is MessageSegment.CodeBlock -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = codeBg,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(MaterialTheme.colorScheme.surfaceContainer)
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = segment.language.lowercase(),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        IconButton(
                                            onClick = { onCopyCode(segment.code) },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.ContentCopy,
                                                contentDescription = stringResource(R.string.action_copy_prompt),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(16.dp)
                                    ) {
                                        Text(
                                            text = segment.code,
                                            fontFamily = JetBrainsMonoFontFamily,
                                            fontSize = 15.sp,
                                            lineHeight = 24.sp,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }

                        is MessageSegment.InlineImage -> {
                            val matchedAttachment = segment.index?.let { idx -> imageAttachments.getOrNull(idx) }
                            val inlineBase64 = if (
                                matchedAttachment == null &&
                                segment.ref.startsWith("data:image/", ignoreCase = true)
                            ) {
                                segment.ref.substringAfter(",", "")
                            } else {
                                ""
                            }
                            if (matchedAttachment != null || inlineBase64.isNotBlank()) {
                                InlineMessageImageCard(
                                    attachment = matchedAttachment,
                                    inlineBase64 = inlineBase64,
                                    alt = segment.alt,
                                    tagSuffix = (segment.index ?: 0).toString(),
                                    onPreviewImage = onPreviewImage
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineMessageImageCard(
    attachment: ChatAttachmentMeta?,
    inlineBase64: String,
    alt: String,
    tagSuffix: String,
    onPreviewImage: ((PreviewImagePayload) -> Unit)?
) {
    val meaningfulAlt = alt.takeIf {
        it.isNotBlank() &&
            !it.equals("crop", ignoreCase = true) &&
            !it.equals("image", ignoreCase = true)
    }
    val title = meaningfulAlt ?: attachment?.fileName ?: "Изображение"
    val bitmap = rememberHighResImageBitmap(
        localPath = attachment?.localPath,
        base64Data = inlineBase64
    )

    Surface(
        onClick = {
            onPreviewImage?.invoke(
                PreviewImagePayload(
                    title = title,
                    localPath = attachment?.localPath,
                    base64Data = inlineBase64
                )
            )
        },
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("message_inline_image_$tagSuffix")
    ) {
        Column {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 110.dp, max = 360.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
            }
            if (meaningfulAlt != null) {
                Text(
                    text = meaningfulAlt,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun MarkdownBlockView(
    block: MarkdownBlock,
    textColor: Color,
    inlineCodeBg: Color,
    accentColor: Color,
    mathColor: Color
) {
    when (block) {
        is MarkdownBlock.Divider -> {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 6.dp),
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant
            )
        }

        is MarkdownBlock.Heading -> {
            val style = when (block.level) {
                1 -> MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                2 -> MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 21.5.sp,
                    lineHeight = 30.sp
                )
                3 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                else -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
            }
            val styled = remember(block.text, inlineCodeBg, accentColor, mathColor, style.fontSize) {
                buildInlineMarkdown(
                    text = block.text,
                    inlineCodeBg = inlineCodeBg,
                    accentColor = accentColor,
                    mathColor = mathColor,
                    baseFontSize = style.fontSize
                )
            }
            Text(
                text = styled,
                style = style,
                color = textColor,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        is MarkdownBlock.Blockquote -> {
            val baseStyle = MaterialTheme.typography.bodyLarge.copy(lineHeight = 31.sp)
            val styled = remember(block.text, inlineCodeBg, accentColor, mathColor) {
                buildInlineMarkdown(
                    text = block.text,
                    inlineCodeBg = inlineCodeBg,
                    accentColor = accentColor,
                    mathColor = mathColor,
                    baseFontSize = baseStyle.fontSize
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(10.dp)
                    )
                    .padding(end = 14.dp, top = 12.dp, bottom = 12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .fillMaxHeight()
                        .background(
                            color = accentColor,
                            shape = RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp)
                        )
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = styled,
                    style = baseStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        is MarkdownBlock.ListItem -> {
            val baseStyle = MaterialTheme.typography.bodyLarge.copy(lineHeight = 31.sp)
            val styled = remember(block.text, inlineCodeBg, accentColor, mathColor) {
                buildInlineMarkdown(
                    text = block.text,
                    inlineCodeBg = inlineCodeBg,
                    accentColor = accentColor,
                    mathColor = mathColor,
                    baseFontSize = baseStyle.fontSize
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = (block.indentLevel * 20).dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = block.marker,
                    style = baseStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = if (block.marker == "•" || block.marker == "◦") accentColor else textColor
                )
                Text(
                    text = styled,
                    style = baseStyle,
                    color = textColor,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        is MarkdownBlock.Table -> {
            val cellStyle: TextStyle = MaterialTheme.typography.bodyMedium.copy(lineHeight = 27.sp)
            val colCount = maxOf(
                block.headers.size,
                block.rows.maxOfOrNull { it.size } ?: 0
            ).coerceAtLeast(1)

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                ) {
                    Row(
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .padding(vertical = 12.dp, horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp)
                    ) {
                        for (c in 0 until colCount) {
                            val headerText = block.headers.getOrElse(c) { "" }
                            val styled = remember(headerText, inlineCodeBg, accentColor, mathColor) {
                                buildInlineMarkdown(
                                    text = headerText,
                                    inlineCodeBg = inlineCodeBg,
                                    accentColor = accentColor,
                                    mathColor = mathColor,
                                    baseFontSize = cellStyle.fontSize
                                )
                            }
                            Text(
                                text = styled,
                                style = cellStyle.copy(fontWeight = FontWeight.Bold),
                                color = textColor,
                                modifier = Modifier.width(140.dp)
                            )
                        }
                    }
                    block.rows.forEachIndexed { rIdx, row ->
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        Row(
                            modifier = Modifier
                                .background(
                                    if (rIdx % 2 == 1) {
                                        MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.35f)
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .padding(vertical = 12.dp, horizontal = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(20.dp)
                        ) {
                            for (c in 0 until colCount) {
                                val cellText = row.getOrElse(c) { "" }
                                val styled = remember(cellText, inlineCodeBg, accentColor, mathColor) {
                                    buildInlineMarkdown(
                                        text = cellText,
                                        inlineCodeBg = inlineCodeBg,
                                        accentColor = accentColor,
                                        mathColor = mathColor,
                                        baseFontSize = cellStyle.fontSize
                                    )
                                }
                                Text(
                                    text = styled,
                                    style = cellStyle,
                                    color = textColor,
                                    textAlign = TextAlign.Start,
                                    modifier = Modifier.width(140.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        is MarkdownBlock.Paragraph -> {
            val baseStyle = MaterialTheme.typography.bodyLarge.copy(lineHeight = 31.sp)
            val styled = remember(block.text, inlineCodeBg, accentColor, mathColor) {
                buildInlineMarkdown(
                    text = block.text,
                    inlineCodeBg = inlineCodeBg,
                    accentColor = accentColor,
                    mathColor = mathColor,
                    baseFontSize = baseStyle.fontSize
                )
            }
            Text(
                text = styled,
                style = baseStyle,
                color = textColor
            )
        }
    }
}

internal fun buildInlineMarkdown(
    text: String,
    inlineCodeBg: Color,
    accentColor: Color,
    mathColor: Color = Color.Unspecified,
    baseFontSize: TextUnit = 19.sp
): AnnotatedString = buildAnnotatedString {
    appendInlineMarkdown(
        text = text,
        builder = this,
        inlineCodeBg = inlineCodeBg,
        accentColor = accentColor,
        mathColor = mathColor,
        baseFontSize = baseFontSize
    )
}

private fun appendInlineMarkdown(
    text: String,
    builder: AnnotatedString.Builder,
    inlineCodeBg: Color,
    accentColor: Color,
    mathColor: Color,
    baseFontSize: TextUnit
) {
    var i = 0
    while (i < text.length) {
        when {
            // Inline LaTeX display math $$...$$ inside a paragraph
            text.startsWith("$$", i) -> {
                val end = text.indexOf("$$", i + 2)
                if (end > i + 2) {
                    val expr = text.substring(i + 2, end)
                    builder.append(LatexMathRenderer.toAnnotatedString(expr, baseFontSize, mathColor))
                    i = end + 2
                } else {
                    builder.append("$$")
                    i += 2
                }
            }

            // Inline LaTeX \[...\] or \(...\)
            text.startsWith("\\(", i) -> {
                val end = text.indexOf("\\)", i + 2)
                if (end > i + 2) {
                    val expr = text.substring(i + 2, end)
                    builder.append(LatexMathRenderer.toAnnotatedString(expr, baseFontSize, mathColor))
                    i = end + 2
                } else {
                    builder.append("\\(")
                    i += 2
                }
            }

            text.startsWith("\\[", i) -> {
                val end = text.indexOf("\\]", i + 2)
                if (end > i + 2) {
                    val expr = text.substring(i + 2, end)
                    builder.append(LatexMathRenderer.toAnnotatedString(expr, baseFontSize, mathColor))
                    i = end + 2
                } else {
                    builder.append("\\[")
                    i += 2
                }
            }

            // Inline LaTeX $...$
            text[i] == '$' -> {
                val end = findClosingInlineDollar(text, i)
                if (end != null) {
                    val expr = text.substring(i + 1, end)
                    builder.append(LatexMathRenderer.toAnnotatedString(expr, baseFontSize, mathColor))
                    i = end + 1
                } else {
                    builder.append('$')
                    i++
                }
            }

            // Escaped punctuation: \$, \*, \_, \`, \~
            text[i] == '\\' && i + 1 < text.length && text[i + 1] in charArrayOf('$', '*', '_', '`', '~', '\\') -> {
                builder.append(text[i + 1])
                i += 2
            }

            // Inline code `...`
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    builder.withStyle(
                        SpanStyle(
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = (baseFontSize.value * 0.85f).sp,
                            background = inlineCodeBg,
                            color = accentColor
                        )
                    ) {
                        append(" ${text.substring(i + 1, end)} ")
                    }
                    i = end + 1
                } else {
                    builder.append('`')
                    i++
                }
            }

            // Bold italic ***...***
            text.startsWith("***", i) -> {
                val end = text.indexOf("***", i + 3)
                if (end > i + 3) {
                    builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
                        appendInlineMarkdown(
                            text.substring(i + 3, end),
                            this,
                            inlineCodeBg,
                            accentColor,
                            mathColor,
                            baseFontSize
                        )
                    }
                    i = end + 3
                } else {
                    builder.append("***")
                    i += 3
                }
            }

            // Bold **...**
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        appendInlineMarkdown(
                            text.substring(i + 2, end),
                            this,
                            inlineCodeBg,
                            accentColor,
                            mathColor,
                            baseFontSize
                        )
                    }
                    i = end + 2
                } else {
                    builder.append("**")
                    i += 2
                }
            }

            // Bold __...__
            text.startsWith("__", i) -> {
                val end = text.indexOf("__", i + 2)
                if (end > i + 2) {
                    builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        appendInlineMarkdown(
                            text.substring(i + 2, end),
                            this,
                            inlineCodeBg,
                            accentColor,
                            mathColor,
                            baseFontSize
                        )
                    }
                    i = end + 2
                } else {
                    builder.append("__")
                    i += 2
                }
            }

            // Strikethrough ~~...~~
            text.startsWith("~~", i) -> {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 2) {
                    builder.withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        appendInlineMarkdown(
                            text.substring(i + 2, end),
                            this,
                            inlineCodeBg,
                            accentColor,
                            mathColor,
                            baseFontSize
                        )
                    }
                    i = end + 2
                } else {
                    builder.append("~~")
                    i += 2
                }
            }

            // Italic *...*
            text[i] == '*' && !text.startsWith("**", i) &&
                i + 1 < text.length && !text[i + 1].isWhitespace() -> {
                val end = findClosingSingleMarker(text, i + 1, '*')
                if (end != null) {
                    builder.withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        appendInlineMarkdown(
                            text.substring(i + 1, end),
                            this,
                            inlineCodeBg,
                            accentColor,
                            mathColor,
                            baseFontSize
                        )
                    }
                    i = end + 1
                } else {
                    builder.append('*')
                    i++
                }
            }

            // Italic _..._ (avoid breaking snake_case words)
            text[i] == '_' && !text.startsWith("__", i) &&
                (i == 0 || !text[i - 1].isLetterOrDigit()) &&
                i + 1 < text.length && !text[i + 1].isWhitespace() -> {
                val end = findClosingSingleMarker(text, i + 1, '_')
                val boundaryOk = end != null && (end + 1 >= text.length || !text[end + 1].isLetterOrDigit())
                if (end != null && boundaryOk) {
                    builder.withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        appendInlineMarkdown(
                            text.substring(i + 1, end),
                            this,
                            inlineCodeBg,
                            accentColor,
                            mathColor,
                            baseFontSize
                        )
                    }
                    i = end + 1
                } else {
                    builder.append('_')
                    i++
                }
            }

            // Markdown link [label](url)
            text[i] == '[' -> {
                val closeBracket = text.indexOf(']', i + 1)
                if (closeBracket > i + 1 && closeBracket + 1 < text.length && text[closeBracket + 1] == '(') {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        val label = text.substring(i + 1, closeBracket)
                        builder.withStyle(
                            SpanStyle(
                                color = accentColor,
                                textDecoration = TextDecoration.Underline
                            )
                        ) {
                            appendInlineMarkdown(
                                label,
                                this,
                                inlineCodeBg,
                                accentColor,
                                mathColor,
                                baseFontSize
                            )
                        }
                        i = closeParen + 1
                    } else {
                        builder.append('[')
                        i++
                    }
                } else {
                    builder.append('[')
                    i++
                }
            }

            else -> {
                builder.append(text[i])
                i++
            }
        }
    }
}

private fun findClosingInlineDollar(text: String, openIndex: Int): Int? {
    if (openIndex > 0 && text[openIndex - 1] == '\\') return null
    if (openIndex + 1 >= text.length) return null
    if (text[openIndex + 1] == '$' || text[openIndex + 1].isWhitespace()) return null

    var i = openIndex + 1
    while (i < text.length) {
        val c = text[i]
        if (c == '\n' || c == '\r') return null
        if (c == '\\') {
            i += 2
            continue
        }
        if (c == '$') {
            if (i + 1 < text.length && text[i + 1] == '$') return null
            if (i + 1 < text.length && text[i + 1].isDigit()) return null
            val inner = text.substring(openIndex + 1, i)
            if (inner.isEmpty()) return null
            val looksLikeCurrency = inner.first().isDigit() &&
                inner.any { it.isWhitespace() } &&
                inner.none { it in charArrayOf('\\', '^', '_', '=', '+', '-', '*', '/', '<', '>', '(', ')', '{', '}') }
            return if (looksLikeCurrency) null else i
        }
        i++
    }
    return null
}

private fun findClosingSingleMarker(text: String, startIndex: Int, marker: Char): Int? {
    var i = startIndex
    while (i < text.length) {
        val c = text[i]
        if (c == '\n' || c == '\r') return null
        if (c == '\\') {
            i += 2
            continue
        }
        // Skip over inline $...$ or `...` so underscores/asterisks inside math/code don't close italic early
        if (c == '$' && marker != '$') {
            val mathEnd = findClosingInlineDollar(text, i)
            if (mathEnd != null) {
                i = mathEnd + 1
                continue
            }
        }
        if (c == '`') {
            val codeEnd = text.indexOf('`', i + 1)
            if (codeEnd > i) {
                i = codeEnd + 1
                continue
            }
        }
        if (c == marker) {
            val isDouble = (i + 1 < text.length && text[i + 1] == marker) ||
                (i > 0 && text[i - 1] == marker && i - 1 >= startIndex)
            if (!isDouble && i > startIndex && !text[i - 1].isWhitespace()) {
                return i
            }
        }
        i++
    }
    return null
}
