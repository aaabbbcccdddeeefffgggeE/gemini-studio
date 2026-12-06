package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.export.ExportedDocument
import com.example.export.OfficeExportEngine
import com.example.ui.theme.JetBrainsMonoFontFamily

sealed interface MessageSegment {
    data class MarkdownText(val text: String) : MessageSegment
    data class CodeBlock(val language: String, val code: String) : MessageSegment
}

data class DetectedExportModule(
    val label: String,
    val buildDocument: () -> ExportedDocument?
)

fun parseMessageSegments(raw: String): List<MessageSegment> {
    if (raw.isEmpty()) return emptyList()
    val segments = mutableListOf<MessageSegment>()
    val fenceRegex = Regex("```([a-zA-Z0-9_+-]*)\\s*\\n([\\s\\S]*?)```")
    var cursor = 0
    for (match in fenceRegex.findAll(raw)) {
        if (match.range.first > cursor) {
            val before = raw.substring(cursor, match.range.first).trim()
            if (before.isNotEmpty()) segments += MessageSegment.MarkdownText(before)
        }
        val lang = match.groupValues[1].trim().ifEmpty { "code" }
        val code = match.groupValues[2].trimEnd()
        segments += MessageSegment.CodeBlock(lang, code)
        cursor = match.range.last + 1
    }
    if (cursor < raw.length) {
        val tail = raw.substring(cursor).trim()
        if (tail.isNotEmpty()) segments += MessageSegment.MarkdownText(tail)
    }
    return segments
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

@Composable
fun GeminiFormattedResponse(
    text: String,
    isError: Boolean,
    onCopyCode: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val segments = remember(text) { parseMessageSegments(text) }
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val inlineCodeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val accentColor = MaterialTheme.colorScheme.primary

    SelectionContainer(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (segments.isEmpty() && text.isNotBlank()) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                )
            } else {
                segments.forEach { segment ->
                    when (segment) {
                        is MessageSegment.MarkdownText -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                segment.text.lines().forEach { line ->
                                    val trimmed = line.trimEnd()
                                    if (trimmed.isBlank()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                    } else {
                                        val isHeading = trimmed.startsWith("#")
                                        val cleanLine = when {
                                            trimmed.startsWith("### ") -> trimmed.removePrefix("### ")
                                            trimmed.startsWith("## ") -> trimmed.removePrefix("## ")
                                            trimmed.startsWith("# ") -> trimmed.removePrefix("# ")
                                            trimmed.startsWith("- ") -> "• ${trimmed.removePrefix("- ")}"
                                            trimmed.startsWith("* ") -> "• ${trimmed.removePrefix("* ")}"
                                            else -> trimmed
                                        }
                                        val styled = remember(cleanLine, inlineCodeBg, accentColor) {
                                            buildInlineMarkdown(cleanLine, inlineCodeBg, accentColor)
                                        }
                                        Text(
                                            text = styled,
                                            style = if (isHeading) {
                                                MaterialTheme.typography.titleMedium
                                            } else {
                                                MaterialTheme.typography.bodyLarge.copy(lineHeight = 23.sp)
                                            },
                                            color = if (isError) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            }
                                        )
                                    }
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
                                            .padding(12.dp)
                                    ) {
                                        Text(
                                            text = segment.code,
                                            fontFamily = JetBrainsMonoFontFamily,
                                            fontSize = 12.5.sp,
                                            lineHeight = 18.sp,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun buildInlineMarkdown(
    text: String,
    inlineCodeBg: androidx.compose.ui.graphics.Color,
    accentColor: androidx.compose.ui.graphics.Color
): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(text.substring(i + 2, end))
                    }
                    i = end + 2
                } else {
                    append(text[i])
                    i++
                }
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 13.sp,
                            background = inlineCodeBg,
                            color = accentColor
                        )
                    ) {
                        append(" ${text.substring(i + 1, end)} ")
                    }
                    i = end + 1
                } else {
                    append(text[i])
                    i++
                }
            }
            else -> {
                append(text[i])
                i++
            }
        }
    }
}
