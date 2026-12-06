package com.example.export

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max

data class ExportedDocument(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray
)

object OfficeExportEngine {

    const val MIME_PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    const val MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MIME_CSV = "text/csv"
    const val MIME_ICS = "text/calendar"
    const val MIME_MD = "text/markdown"
    const val MIME_SVG = "image/svg+xml"

    fun sanitizeBaseName(raw: String?, fallback: String): String {
        val cleaned = raw.orEmpty()
            .trim()
            .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
            .trim('_')
            .take(64)
        return cleaned.ifBlank { fallback }
    }

    private data class SlideImageData(
        val ext: String,
        val mime: String,
        val bytes: ByteArray,
        val entryName: String
    )

    private fun parseSlideImage(slideObj: JSONObject, slideNum: Int): SlideImageData? {
        val raw = slideObj.optString("image_base64").trim()
        if (!raw.startsWith("data:image/")) return null
        val comma = raw.indexOf(',')
        if (comma < 0) return null
        val header = raw.substring(5, comma).lowercase()
        val payload = raw.substring(comma + 1).replace(Regex("\\s+"), "")
        val bytes = runCatching { Base64.decode(payload, Base64.DEFAULT) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val (ext, mime) = when {
            header.contains("image/png") || hasPngMagic(bytes) -> "png" to "image/png"
            header.contains("image/jpeg") || header.contains("image/jpg") || hasJpegMagic(bytes) -> "jpg" to "image/jpeg"
            else -> return null
        }
        return SlideImageData(
            ext = ext,
            mime = mime,
            bytes = bytes,
            entryName = "ppt/media/image$slideNum.$ext"
        )
    }

    private fun hasPngMagic(bytes: ByteArray): Boolean =
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()

    private fun hasJpegMagic(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()

    fun buildPptxFromJson(rawJson: String): ExportedDocument? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val slidesArray = root.optJSONArray("slides") ?: return null
        if (slidesArray.length() == 0) return null

        val title = root.optString("title").ifBlank { "Презентация" }
        val theme = root.optJSONObject("theme")
        val bgHex = normalizeHexColor(theme?.optString("bg"), "0F172A")
        val fgHex = normalizeHexColor(theme?.optString("text"), "F8FAFC")
        val accentHex = normalizeHexColor(theme?.optString("accent"), "38BDF8")

        val slideCount = slidesArray.length()
        val notesIndices = mutableListOf<Int>()
        val slideImages = arrayOfNulls<SlideImageData>(slideCount)
        val imageMimeTypes = linkedMapOf<String, String>()
        for (i in 0 until slideCount) {
            val s = slidesArray.optJSONObject(i)
            if (s != null) {
                if (s.optString("notes").isNotBlank()) {
                    notesIndices += i + 1
                }
                val img = parseSlideImage(s, i + 1)
                if (img != null) {
                    slideImages[i] = img
                    imageMimeTypes[img.ext] = img.mime
                }
            }
        }
        val hasAnyNotes = notesIndices.isNotEmpty()

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putTextEntry(
                "[Content_Types].xml",
                buildPptxContentTypes(slideCount, notesIndices, imageMimeTypes)
            )
            zip.putTextEntry("_rels/.rels", PPTX_ROOT_RELS)
            zip.putTextEntry("docProps/core.xml", buildDocPropsCoreXml(title))
            zip.putTextEntry("docProps/app.xml", buildPptxDocPropsAppXml(slideCount, notesIndices.size))
            zip.putTextEntry("ppt/presentation.xml", buildPptxPresentationXml(slideCount, hasAnyNotes))
            zip.putTextEntry("ppt/_rels/presentation.xml.rels", buildPptxPresentationRels(slideCount, hasAnyNotes))
            zip.putTextEntry("ppt/presProps.xml", PPTX_PRES_PROPS_XML)
            zip.putTextEntry("ppt/viewProps.xml", PPTX_VIEW_PROPS_XML)
            zip.putTextEntry("ppt/tableStyles.xml", PPTX_TABLE_STYLES_XML)
            zip.putTextEntry("ppt/theme/theme1.xml", buildPptxThemeXml(bgHex, fgHex, accentHex))
            zip.putTextEntry("ppt/slideMasters/slideMaster1.xml", buildPptxSlideMasterXml())
            zip.putTextEntry("ppt/slideMasters/_rels/slideMaster1.xml.rels", PPTX_SLIDE_MASTER_RELS)
            zip.putTextEntry("ppt/slideLayouts/slideLayout1.xml", PPTX_SLIDE_LAYOUT_XML)
            zip.putTextEntry("ppt/slideLayouts/_rels/slideLayout1.xml.rels", PPTX_SLIDE_LAYOUT_RELS)
            if (hasAnyNotes) {
                zip.putTextEntry("ppt/notesMasters/notesMaster1.xml", PPTX_NOTES_MASTER_XML)
                zip.putTextEntry("ppt/notesMasters/_rels/notesMaster1.xml.rels", PPTX_NOTES_MASTER_RELS)
            }

            for (i in 0 until slideCount) {
                val slideNum = i + 1
                val slideObj = slidesArray.optJSONObject(i) ?: JSONObject()
                val notes = slideObj.optString("notes").trim()
                val hasNotes = notes.isNotBlank()
                val img = slideImages[i]
                val imageRelId = when {
                    img == null -> null
                    hasNotes -> "rId3"
                    else -> "rId2"
                }

                if (img != null) {
                    zip.putNextEntry(ZipEntry(img.entryName))
                    zip.write(img.bytes)
                    zip.closeEntry()
                }

                zip.putTextEntry(
                    "ppt/slides/slide$slideNum.xml",
                    buildPptxSlideXml(slideObj, i, title, bgHex, fgHex, accentHex, imageRelId = imageRelId)
                )
                zip.putTextEntry(
                    "ppt/slides/_rels/slide$slideNum.xml.rels",
                    buildPptxSlideRels(slideNum, hasNotes, img, imageRelId)
                )

                if (hasNotes) {
                    zip.putTextEntry(
                        "ppt/notesSlides/notesSlide$slideNum.xml",
                        buildPptxNotesXml(notes)
                    )
                    zip.putTextEntry(
                        "ppt/notesSlides/_rels/notesSlide$slideNum.xml.rels",
                        buildPptxNotesRels(slideNum)
                    )
                }
            }
        }

        val fileName = "${sanitizeBaseName(title, "presentation")}.pptx"
        return ExportedDocument(fileName = fileName, mimeType = MIME_PPTX, bytes = baos.toByteArray())
    }

    fun buildXlsxFromJson(rawJson: String): ExportedDocument? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val title = root.optString("title").ifBlank { "Таблица" }
        val sheets = parseSheets(root, title)
        if (sheets.isEmpty()) return null

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putTextEntry("[Content_Types].xml", buildXlsxContentTypes(sheets.size))
            zip.putTextEntry("_rels/.rels", XLSX_ROOT_RELS)
            zip.putTextEntry("xl/workbook.xml", buildXlsxWorkbookXml(sheets))
            zip.putTextEntry("xl/_rels/workbook.xml.rels", buildXlsxWorkbookRels(sheets.size))
            zip.putTextEntry("xl/styles.xml", XLSX_STYLES_XML)
            sheets.forEachIndexed { idx, sheet ->
                zip.putTextEntry(
                    "xl/worksheets/sheet${idx + 1}.xml",
                    buildXlsxSheetXml(sheet)
                )
            }
        }

        val fileName = "${sanitizeBaseName(title, "spreadsheet")}.xlsx"
        return ExportedDocument(fileName = fileName, mimeType = MIME_XLSX, bytes = baos.toByteArray())
    }

    fun buildCsvFromJson(rawJson: String): ExportedDocument? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val title = root.optString("title").ifBlank { "table" }
        val sheets = parseSheets(root, title)
        val first = sheets.firstOrNull() ?: return null

        val sb = StringBuilder()
        sb.append('\uFEFF')
        if (first.columns.isNotEmpty()) {
            sb.append(first.columns.joinToString(",") { csvEscape(it) }).append("\r\n")
        }
        first.rows.forEach { row ->
            sb.append(row.joinToString(",") { csvEscape(it) }).append("\r\n")
        }

        val fileName = "${sanitizeBaseName(title, "table")}.csv"
        return ExportedDocument(
            fileName = fileName,
            mimeType = MIME_CSV,
            bytes = sb.toString().toByteArray(StandardCharsets.UTF_8)
        )
    }

    fun buildWordFromJson(rawJson: String): ExportedDocument? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val title = root.optString("title").ifBlank { "Документ" }
        val subtitle = root.optString("subtitle").trim()

        val bodyXml = StringBuilder()
        bodyXml.append(docxParagraphXml(title, style = "Title", spacingAfter = 140))
        if (subtitle.isNotBlank()) {
            bodyXml.append(docxParagraphXml(subtitle, style = "Subtitle", spacingAfter = 240, colorHex = "475569"))
        }

        val sections = root.optJSONArray("sections")
        val blocks = root.optJSONArray("blocks")
        val paragraphs = root.optJSONArray("paragraphs")

        if (sections != null) {
            for (i in 0 until sections.length()) {
                val sec = sections.optJSONObject(i) ?: continue
                appendDocxSection(bodyXml, sec)
            }
        } else if (blocks != null) {
            for (i in 0 until blocks.length()) {
                val blk = blocks.optJSONObject(i)
                if (blk != null) {
                    appendDocxSection(bodyXml, blk)
                } else {
                    val txt = blocks.optString(i).trim()
                    if (txt.isNotBlank()) bodyXml.append(docxParagraphXml(txt))
                }
            }
        } else if (paragraphs != null) {
            for (i in 0 until paragraphs.length()) {
                val txt = paragraphs.optString(i).trim()
                if (txt.isNotBlank()) bodyXml.append(docxParagraphXml(txt))
            }
        } else {
            val content = root.optString("content").trim()
            if (content.isNotBlank()) {
                content.split("\n\n").forEach { para ->
                    bodyXml.append(docxParagraphXml(para.trim()))
                }
            }
        }

        val documentXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                $bodyXml
                <w:sectPr>
                  <w:pgSz w:w="11906" w:h="16838"/>
                  <w:pgMar w:top="1134" w:right="1134" w:bottom="1134" w:left="1134"/>
                </w:sectPr>
              </w:body>
            </w:document>
        """.trimIndent()

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putTextEntry("[Content_Types].xml", DOCX_CONTENT_TYPES)
            zip.putTextEntry("_rels/.rels", DOCX_ROOT_RELS)
            zip.putTextEntry("word/_rels/document.xml.rels", DOCX_DOC_RELS)
            zip.putTextEntry("word/styles.xml", DOCX_STYLES_XML)
            zip.putTextEntry("word/document.xml", documentXml)
        }

        val fileName = "${sanitizeBaseName(title, "document")}.docx"
        return ExportedDocument(fileName = fileName, mimeType = MIME_DOCX, bytes = baos.toByteArray())
    }

    fun buildCalendarIcsFromJson(rawJson: String): ExportedDocument? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val events = root.optJSONArray("events") ?: return null
        if (events.length() == 0) return null

        val calTitle = root.optString("title").ifBlank { "Расписание" }
        val sb = StringBuilder()
        sb.append("BEGIN:VCALENDAR\r\n")
        sb.append("VERSION:2.0\r\n")
        sb.append("PRODID:-//Studio Dock//AI Calendar Agent//RU\r\n")
        sb.append("X-WR-CALNAME:${icsEscape(calTitle)}\r\n")

        val nowStamp = formatIcsTimestamp(System.currentTimeMillis())
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val summary = ev.optString("title").ifBlank { ev.optString("summary", "Событие ${i + 1}") }
            val startRaw = ev.optString("start").ifBlank { ev.optString("date") }
            val endRaw = ev.optString("end")
            val dtStart = normalizeIcsDateTime(startRaw) ?: continue
            val dtEnd = normalizeIcsDateTime(endRaw) ?: fallbackIcsEnd(dtStart)
            val location = ev.optString("location").trim()
            val desc = ev.optString("description").trim()

            sb.append("BEGIN:VEVENT\r\n")
            sb.append("UID:studiodock-${System.currentTimeMillis()}-$i@studiodock\r\n")
            sb.append("DTSTAMP:$nowStamp\r\n")
            if (dtStart.length == 8) {
                sb.append("DTSTART;VALUE=DATE:$dtStart\r\n")
                sb.append("DTEND;VALUE=DATE:$dtEnd\r\n")
            } else {
                sb.append("DTSTART:$dtStart\r\n")
                sb.append("DTEND:$dtEnd\r\n")
            }
            sb.append("SUMMARY:${icsEscape(summary)}\r\n")
            if (location.isNotBlank()) sb.append("LOCATION:${icsEscape(location)}\r\n")
            if (desc.isNotBlank()) sb.append("DESCRIPTION:${icsEscape(desc)}\r\n")
            sb.append("END:VEVENT\r\n")
        }
        sb.append("END:VCALENDAR\r\n")

        val fileName = "${sanitizeBaseName(calTitle, "schedule")}.ics"
        return ExportedDocument(
            fileName = fileName,
            mimeType = MIME_ICS,
            bytes = sb.toString().toByteArray(StandardCharsets.UTF_8)
        )
    }

    fun buildTasksMarkdownFromJson(rawJson: String): ExportedDocument? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val title = root.optString("title").ifBlank { "Чек-лист" }
        val items = root.optJSONArray("items") ?: root.optJSONArray("tasks") ?: return null

        val sb = StringBuilder()
        sb.append("# ").append(title).append("\n\n")
        for (i in 0 until items.length()) {
            val itemObj = items.optJSONObject(i)
            if (itemObj != null) {
                val text = itemObj.optString("text").ifBlank { itemObj.optString("title") }
                val done = itemObj.optBoolean("done", false)
                val priority = itemObj.optString("priority").trim()
                val category = itemObj.optString("category").trim()
                val meta = listOfNotNull(
                    category.takeIf { it.isNotBlank() },
                    priority.takeIf { it.isNotBlank() }
                ).joinToString(" · ")
                sb.append(if (done) "- [x] " else "- [ ] ").append(text)
                if (meta.isNotBlank()) sb.append(" _(").append(meta).append(")_")
                sb.append('\n')
            } else {
                val text = items.optString(i).trim()
                if (text.isNotBlank()) sb.append("- [ ] ").append(text).append('\n')
            }
        }

        val fileName = "${sanitizeBaseName(title, "checklist")}.md"
        return ExportedDocument(
            fileName = fileName,
            mimeType = MIME_MD,
            bytes = sb.toString().toByteArray(StandardCharsets.UTF_8)
        )
    }

    // ---- Internal Helpers: PPTX ----

    private fun normalizeHexColor(raw: String?, fallback: String): String {
        val hex = raw.orEmpty().trim().removePrefix("#").uppercase()
        return if (hex.matches(Regex("[0-9A-F]{6}"))) hex else fallback
    }

    private fun buildPptxContentTypes(
        slideCount: Int,
        notesIndices: List<Int>,
        imageMimeTypes: Map<String, String>
    ): String {
        val imgDefaults = StringBuilder()
        imageMimeTypes.forEach { (ext, mime) ->
            imgDefaults.append("""<Default Extension="$ext" ContentType="$mime"/>""")
        }
        val notesMasterOverride = if (notesIndices.isNotEmpty()) {
            """<Override PartName="/ppt/notesMasters/notesMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesMaster+xml"/>"""
        } else ""
        val overrides = StringBuilder()
        for (i in 1..slideCount) {
            overrides.append("""<Override PartName="/ppt/slides/slide$i.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>""")
        }
        notesIndices.forEach { n ->
            overrides.append("""<Override PartName="/ppt/notesSlides/notesSlide$n.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"/>""")
        }
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Default Extension="xml" ContentType="application/xml"/>
              $imgDefaults
              <Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>
              <Override PartName="/docProps/app.xml" ContentType="application/vnd.openxmlformats-officedocument.extended-properties+xml"/>
              <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>
              <Override PartName="/ppt/presProps.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presProps+xml"/>
              <Override PartName="/ppt/viewProps.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.viewProps+xml"/>
              <Override PartName="/ppt/tableStyles.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.tableStyles+xml"/>
              <Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/>
              <Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/>
              <Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>
              $notesMasterOverride
              $overrides
            </Types>
        """.trimIndent()
    }

    private fun buildPptxPresentationXml(slideCount: Int, hasAnyNotes: Boolean): String {
        val sldIds = StringBuilder()
        for (i in 1..slideCount) {
            sldIds.append("""<p:sldId id="${255 + i}" r:id="rId${i + 1}"/>""")
        }
        val notesMasterLst = if (hasAnyNotes) {
            """<p:notesMasterIdLst><p:notesMasterId r:id="rId${slideCount + 6}"/></p:notesMasterIdLst>"""
        } else ""
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <p:presentation xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" saveSubsetFonts="1">
              <p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst>
              $notesMasterLst
              <p:sldIdLst>$sldIds</p:sldIdLst>
              <p:sldSz cx="9144000" cy="5143500" type="screen16x9"/>
              <p:notesSz cx="6858000" cy="9144000"/>
              <p:defaultTextStyle><a:defPPr><a:defRPr lang="ru-RU"/></a:defPPr></p:defaultTextStyle>
            </p:presentation>
        """.trimIndent()
    }

    private fun buildPptxPresentationRels(slideCount: Int, hasAnyNotes: Boolean): String {
        val rels = StringBuilder()
        rels.append("""<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="slideMasters/slideMaster1.xml"/>""")
        for (i in 1..slideCount) {
            rels.append("""<Relationship Id="rId${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide$i.xml"/>""")
        }
        rels.append("""<Relationship Id="rId${slideCount + 2}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/presProps" Target="presProps.xml"/>""")
        rels.append("""<Relationship Id="rId${slideCount + 3}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/viewProps" Target="viewProps.xml"/>""")
        rels.append("""<Relationship Id="rId${slideCount + 4}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="theme/theme1.xml"/>""")
        rels.append("""<Relationship Id="rId${slideCount + 5}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/tableStyles" Target="tableStyles.xml"/>""")
        if (hasAnyNotes) {
            rels.append("""<Relationship Id="rId${slideCount + 6}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesMaster" Target="notesMasters/notesMaster1.xml"/>""")
        }
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              $rels
            </Relationships>
        """.trimIndent()
    }

    private fun buildPptxSlideRels(
        slideNum: Int,
        hasNotes: Boolean,
        image: SlideImageData?,
        imageRelId: String?
    ): String {
        val notesRel = if (hasNotes) {
            """<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide$slideNum.xml"/>"""
        } else ""
        val imgRel = if (image != null && imageRelId != null) {
            """<Relationship Id="$imageRelId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../media/image$slideNum.${image.ext}"/>"""
        } else ""
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
              $notesRel
              $imgRel
            </Relationships>
        """.trimIndent()
    }

    private fun buildPptxNotesRels(slideNum: Int): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="../slides/slide$slideNum.xml"/>
          <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesMaster" Target="../notesMasters/notesMaster1.xml"/>
        </Relationships>
    """.trimIndent()

    private fun buildPptxNotesXml(notes: String): String {
        val paragraphs = notes
            .replace("\r\n", "\n")
            .split("\n")
            .joinToString("") { line ->
                """<a:p><a:r><a:rPr lang="ru-RU" sz="1400" dirty="0"/><a:t xml:space="preserve">${xmlEscape(line)}</a:t></a:r></a:p>"""
            }
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <p:notes xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
              <p:cSld>
                <p:spTree>
                  <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
                  <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
                  <p:sp>
                    <p:nvSpPr><p:cNvPr id="2" name="Notes"/><p:cNvSpPr><a:spLocks noGrp="1"/></p:cNvSpPr><p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr>
                    <p:spPr><a:xfrm><a:off x="685800" y="1371600"/><a:ext cx="5486400" cy="6858000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>
                    <p:txBody>
                      <a:bodyPr wrap="square" rtlCol="0"/>
                      <a:lstStyle/>
                      $paragraphs
                    </p:txBody>
                  </p:sp>
                </p:spTree>
              </p:cSld>
              <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>
            </p:notes>
        """.trimIndent()
    }

    private fun buildPptxSlideXml(
        slideObj: JSONObject,
        index: Int,
        deckTitle: String,
        bgHex: String,
        fgHex: String,
        accentHex: String,
        imageRelId: String?
    ): String {
        val hasImage = imageRelId != null
        val layout = slideObj.optString("layout")
        val isCover = layout.equals("cover", ignoreCase = true) || index == 0
        val title = slideObj.optString("title").ifBlank { if (isCover) deckTitle else "Слайд ${index + 1}" }
        val subtitle = slideObj.optString("subtitle").trim()
        val bullets = jsonArrayToStrings(slideObj.optJSONArray("bullets"))
        val left = jsonArrayToStrings(slideObj.optJSONArray("left"))
        val right = jsonArrayToStrings(slideObj.optJSONArray("right"))

        val shapes = StringBuilder()
        var shapeId = 2

        if (isCover) {
            val titleCx = if (hasImage) 4572000 else 7680960
            val titleX = if (hasImage) 548640 else 731520
            val align = if (hasImage) "l" else "ctr"
            shapes.append(
                pptxTextBox(
                    id = shapeId++,
                    name = "Title",
                    x = titleX,
                    y = 1371600,
                    cx = titleCx,
                    cy = 1371600,
                    paragraphsXml = pptxParagraph(title, fontSizePt = 34, bold = true, colorHex = accentHex, align = align)
                )
            )
            if (subtitle.isNotBlank()) {
                shapes.append(
                    pptxTextBox(
                        id = shapeId++,
                        name = "Subtitle",
                        x = if (hasImage) 548640 else 914400,
                        y = 2834640,
                        cx = if (hasImage) 4572000 else 7315200,
                        cy = 1097280,
                        paragraphsXml = pptxParagraph(subtitle, fontSizePt = 18, bold = false, colorHex = fgHex, align = align)
                    )
                )
            }
            if (imageRelId != null) {
                shapes.append(
                    pptxPictureXml(
                        id = shapeId++,
                        name = "CoverImage",
                        relId = imageRelId,
                        x = 5394960,
                        y = 914400,
                        cx = 3291840,
                        cy = 3291840
                    )
                )
            }
        } else {
            shapes.append(
                pptxTextBox(
                    id = shapeId++,
                    name = "SlideTitle",
                    x = 548640,
                    y = 365760,
                    cx = 8046720,
                    cy = 731520,
                    paragraphsXml = pptxParagraph(title, fontSizePt = 26, bold = true, colorHex = accentHex, align = "l")
                )
            )
            val contentWidth = if (hasImage) 4389120 else 7863840
            if (left.isNotEmpty() || right.isNotEmpty()) {
                val colWidth = if (hasImage) 2103120 else 3840480
                val rightX = if (hasImage) 2834640 else 4754880
                if (left.isNotEmpty()) {
                    val leftParas = left.joinToString("") { pptxBulletParagraph(it, fontSizePt = 16, colorHex = fgHex) }
                    shapes.append(
                        pptxTextBox(
                            id = shapeId++,
                            name = "LeftCol",
                            x = 548640,
                            y = 1280160,
                            cx = colWidth,
                            cy = 3474720,
                            paragraphsXml = leftParas
                        )
                    )
                }
                if (right.isNotEmpty()) {
                    val rightParas = right.joinToString("") { pptxBulletParagraph(it, fontSizePt = 16, colorHex = fgHex) }
                    shapes.append(
                        pptxTextBox(
                            id = shapeId++,
                            name = "RightCol",
                            x = rightX,
                            y = 1280160,
                            cx = colWidth,
                            cy = 3474720,
                            paragraphsXml = rightParas
                        )
                    )
                }
            } else if (bullets.isNotEmpty()) {
                val bulletParas = bullets.joinToString("") {
                    pptxBulletParagraph(it, fontSizePt = 18, colorHex = fgHex)
                }
                shapes.append(
                    pptxTextBox(
                        id = shapeId++,
                        name = "Content",
                        x = 640080,
                        y = 1280160,
                        cx = contentWidth,
                        cy = 3474720,
                        paragraphsXml = bulletParas
                    )
                )
            } else if (subtitle.isNotBlank()) {
                shapes.append(
                    pptxTextBox(
                        id = shapeId++,
                        name = "Body",
                        x = 640080,
                        y = 1280160,
                        cx = contentWidth,
                        cy = 3474720,
                        paragraphsXml = pptxParagraph(subtitle, fontSizePt = 18, bold = false, colorHex = fgHex, align = "l")
                    )
                )
            }
            if (imageRelId != null) {
                shapes.append(
                    pptxPictureXml(
                        id = shapeId++,
                        name = "SlideImage",
                        relId = imageRelId,
                        x = 5212080,
                        y = 1280160,
                        cx = 3383280,
                        cy = 3291840
                    )
                )
            }
        }

        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
              <p:cSld>
                <p:bg>
                  <p:bgPr>
                    <a:solidFill><a:srgbClr val="$bgHex"/></a:solidFill>
                    <a:effectLst/>
                  </p:bgPr>
                </p:bg>
                <p:spTree>
                  <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
                  <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
                  $shapes
                </p:spTree>
              </p:cSld>
              <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>
            </p:sld>
        """.trimIndent()
    }

    private fun pptxPictureXml(
        id: Int,
        name: String,
        relId: String,
        x: Int,
        y: Int,
        cx: Int,
        cy: Int
    ): String = """
        <p:pic>
          <p:nvPicPr>
            <p:cNvPr id="$id" name="${xmlEscape(name)}"/>
            <p:cNvPicPr><a:picLocks noChangeAspect="1"/></p:cNvPicPr>
            <p:nvPr/>
          </p:nvPicPr>
          <p:blipFill>
            <a:blip r:embed="$relId"/>
            <a:stretch><a:fillRect/></a:stretch>
          </p:blipFill>
          <p:spPr>
            <a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$cx" cy="$cy"/></a:xfrm>
            <a:prstGeom prst="rect"><a:avLst/></a:prstGeom>
            <a:noFill/>
          </p:spPr>
        </p:pic>
    """.trimIndent()

    private fun pptxTextBox(
        id: Int,
        name: String,
        x: Int,
        y: Int,
        cx: Int,
        cy: Int,
        paragraphsXml: String
    ): String = """
        <p:sp>
          <p:nvSpPr><p:cNvPr id="$id" name="${xmlEscape(name)}"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>
          <p:spPr>
            <a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$cx" cy="$cy"/></a:xfrm>
            <a:prstGeom prst="rect"><a:avLst/></a:prstGeom>
            <a:noFill/>
          </p:spPr>
          <p:txBody>
            <a:bodyPr wrap="square" rtlCol="0"/>
            <a:lstStyle/>
            $paragraphsXml
          </p:txBody>
        </p:sp>
    """.trimIndent()

    private fun pptxParagraph(
        text: String,
        fontSizePt: Int,
        bold: Boolean,
        colorHex: String,
        align: String
    ): String {
        val boldAttr = if (bold) " b=\"1\"" else ""
        val lines = text.replace("\r\n", "\n").split("\n")
        return lines.joinToString("") { line ->
            """
                <a:p>
                  <a:pPr algn="$align"/>
                  <a:r>
                    <a:rPr lang="ru-RU" sz="${fontSizePt * 100}"$boldAttr dirty="0">
                      <a:solidFill><a:srgbClr val="$colorHex"/></a:solidFill>
                    </a:rPr>
                    <a:t xml:space="preserve">${xmlEscape(line)}</a:t>
                  </a:r>
                </a:p>
            """.trimIndent()
        }
    }

    private fun pptxBulletParagraph(text: String, fontSizePt: Int, colorHex: String): String {
        val cleanLine = text.replace("\r\n", " ").replace("\n", " ")
        return """
            <a:p>
              <a:pPr marL="285750" indent="-285750">
                <a:spcAft><a:spcPts val="1000"/></a:spcAft>
                <a:buChar char="•"/>
              </a:pPr>
              <a:r>
                <a:rPr lang="ru-RU" sz="${fontSizePt * 100}" dirty="0">
                  <a:solidFill><a:srgbClr val="$colorHex"/></a:solidFill>
                </a:rPr>
                <a:t xml:space="preserve">${xmlEscape(cleanLine)}</a:t>
              </a:r>
            </a:p>
        """.trimIndent()
    }

    private fun buildPptxThemeXml(bgHex: String, fgHex: String, accentHex: String): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="StudioDockTheme">
          <a:themeElements>
            <a:clrScheme name="StudioDock">
              <a:dk1><a:srgbClr val="$bgHex"/></a:dk1>
              <a:lt1><a:srgbClr val="$fgHex"/></a:lt1>
              <a:dk2><a:srgbClr val="1E293B"/></a:dk2>
              <a:lt2><a:srgbClr val="E2E8F0"/></a:lt2>
              <a:accent1><a:srgbClr val="$accentHex"/></a:accent1>
              <a:accent2><a:srgbClr val="818CF8"/></a:accent2>
              <a:accent3><a:srgbClr val="34D399"/></a:accent3>
              <a:accent4><a:srgbClr val="FBBF24"/></a:accent4>
              <a:accent5><a:srgbClr val="F472B6"/></a:accent5>
              <a:accent6><a:srgbClr val="60A5FA"/></a:accent6>
              <a:hlink><a:srgbClr val="$accentHex"/></a:hlink>
              <a:folHlink><a:srgbClr val="818CF8"/></a:folHlink>
            </a:clrScheme>
            <a:fontScheme name="StudioDockFonts">
              <a:majorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:majorFont>
              <a:minorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:minorFont>
            </a:fontScheme>
            <a:fmtScheme name="Office">
              <a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst>
              <a:lnStyleLst><a:ln w="9525"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="19050"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="25400"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst>
              <a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst>
              <a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst>
            </a:fmtScheme>
          </a:themeElements>
        </a:theme>
    """.trimIndent()

    private fun buildPptxSlideMasterXml(): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <p:sldMaster xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
          <p:cSld>
            <p:spTree>
              <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
              <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
            </p:spTree>
          </p:cSld>
          <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
          <p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst>
          <p:txStyles>
            <p:titleStyle>
              <a:lvl1pPr algn="ctr"><a:defRPr sz="4400" kern="1200"><a:solidFill><a:schemeClr val="tx1"/></a:solidFill><a:latin typeface="+mj-lt"/></a:defRPr></a:lvl1pPr>
            </p:titleStyle>
            <p:bodyStyle>
              <a:lvl1pPr marL="342900" indent="-342900"><a:defRPr sz="2800" kern="1200"><a:solidFill><a:schemeClr val="tx1"/></a:solidFill><a:latin typeface="+mn-lt"/></a:defRPr></a:lvl1pPr>
            </p:bodyStyle>
            <p:otherStyle>
              <a:defPPr><a:defRPr lang="ru-RU"/></a:defPPr>
            </p:otherStyle>
          </p:txStyles>
        </p:sldMaster>
    """.trimIndent()

    private fun buildDocPropsCoreXml(title: String): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" xmlns:dcmitype="http://purl.org/dc/dcmitype/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
          <dc:title>${xmlEscape(title)}</dc:title>
          <dc:creator>Studio Dock</dc:creator>
          <cp:revision>1</cp:revision>
        </cp:coreProperties>
    """.trimIndent()

    private fun buildPptxDocPropsAppXml(slideCount: Int, notesCount: Int): String = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/extended-properties" xmlns:vt="http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes">
          <Application>Studio Dock</Application>
          <PresentationFormat>On-screen Show (16:9)</PresentationFormat>
          <Slides>$slideCount</Slides>
          <Notes>$notesCount</Notes>
          <HiddenSlides>0</HiddenSlides>
        </Properties>
    """.trimIndent()

    // ---- Internal Helpers: XLSX ----

    private data class ParsedSheet(
        val name: String,
        val columns: List<String>,
        val rows: List<List<String>>
    )

    private fun parseSheets(root: JSONObject, fallbackTitle: String): List<ParsedSheet> {
        val out = mutableListOf<ParsedSheet>()
        val sheetsArray = root.optJSONArray("sheets")
        if (sheetsArray != null && sheetsArray.length() > 0) {
            for (i in 0 until sheetsArray.length()) {
                val obj = sheetsArray.optJSONObject(i) ?: continue
                val name = sanitizeExcelSheetName(obj.optString("name").ifBlank { "Лист ${i + 1}" })
                val cols = jsonArrayToStrings(obj.optJSONArray("columns") ?: obj.optJSONArray("headers"))
                val rows = parseRowsArray(obj.optJSONArray("rows"))
                out += ParsedSheet(name = name, columns = cols, rows = rows)
            }
        } else {
            val cols = jsonArrayToStrings(root.optJSONArray("columns") ?: root.optJSONArray("headers"))
            val rows = parseRowsArray(root.optJSONArray("rows"))
            if (cols.isNotEmpty() || rows.isNotEmpty()) {
                out += ParsedSheet(name = sanitizeExcelSheetName(fallbackTitle), columns = cols, rows = rows)
            }
        }
        return out
    }

    private fun parseRowsArray(rowsArr: JSONArray?): List<List<String>> {
        if (rowsArr == null) return emptyList()
        val result = mutableListOf<List<String>>()
        for (i in 0 until rowsArr.length()) {
            val rowArr = rowsArr.optJSONArray(i)
            if (rowArr != null) {
                val row = mutableListOf<String>()
                for (c in 0 until rowArr.length()) {
                    val v = rowArr.opt(c)
                    row += if (v == null || v == JSONObject.NULL) "" else v.toString()
                }
                result += row
            }
        }
        return result
    }

    private fun sanitizeExcelSheetName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/?*\\[\\]:]"), " ").trim().take(31)
        return cleaned.ifBlank { "Sheet1" }
    }

    private fun buildXlsxContentTypes(sheetCount: Int): String {
        val sheetsXml = StringBuilder()
        for (i in 1..sheetCount) {
            sheetsXml.append("""<Override PartName="/xl/worksheets/sheet$i.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
        }
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Default Extension="xml" ContentType="application/xml"/>
              <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
              <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
              $sheetsXml
            </Types>
        """.trimIndent()
    }

    private fun buildXlsxWorkbookXml(sheets: List<ParsedSheet>): String {
        val sheetsXml = StringBuilder()
        sheets.forEachIndexed { idx, sheet ->
            sheetsXml.append("""<sheet name="${xmlEscape(sheet.name)}" sheetId="${idx + 1}" r:id="rId${idx + 1}"/>""")
        }
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <sheets>$sheetsXml</sheets>
            </workbook>
        """.trimIndent()
    }

    private fun buildXlsxWorkbookRels(sheetCount: Int): String {
        val rels = StringBuilder()
        for (i in 1..sheetCount) {
            rels.append("""<Relationship Id="rId$i" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$i.xml"/>""")
        }
        rels.append("""<Relationship Id="rId${sheetCount + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              $rels
            </Relationships>
        """.trimIndent()
    }

    private fun buildXlsxSheetXml(sheet: ParsedSheet): String {
        val maxCols = max(
            sheet.columns.size,
            sheet.rows.maxOfOrNull { it.size } ?: 0
        ).coerceAtLeast(1)
        val colWidths = IntArray(maxCols) { 12 }

        sheet.columns.forEachIndexed { c, h ->
            colWidths[c] = max(colWidths[c], (h.length + 4).coerceAtMost(42))
        }
        sheet.rows.forEach { row ->
            row.forEachIndexed { c, v ->
                if (c < maxCols) {
                    val displayLen = if (v.startsWith("=")) 14 else v.length
                    colWidths[c] = max(colWidths[c], (displayLen + 3).coerceAtMost(46))
                }
            }
        }

        val colsXml = StringBuilder("<cols>")
        colWidths.forEachIndexed { idx, width ->
            colsXml.append("""<col min="${idx + 1}" max="${idx + 1}" width="$width" customWidth="1"/>""")
        }
        colsXml.append("</cols>")

        val rowsXml = StringBuilder("<sheetData>")
        var rowIndex = 1

        if (sheet.columns.isNotEmpty()) {
            rowsXml.append("""<row r="$rowIndex" ht="24" customHeight="1">""")
            sheet.columns.forEachIndexed { c, header ->
                val ref = "${excelColName(c)}$rowIndex"
                rowsXml.append("""<c r="$ref" s="1" t="inlineStr"><is><t>${xmlEscape(header)}</t></is></c>""")
            }
            rowsXml.append("</row>")
            rowIndex++
        }

        sheet.rows.forEach { row ->
            rowsXml.append("""<row r="$rowIndex">""")
            row.forEachIndexed { c, value ->
                val ref = "${excelColName(c)}$rowIndex"
                val trimmed = value.trim()
                val num = trimmed.toDoubleOrNull()
                val isNumeric = num != null && num.isFinite() &&
                    !(trimmed.length > 1 && trimmed.startsWith("0") && trimmed[1].isDigit())
                when {
                    trimmed.startsWith("=") && trimmed.length > 1 -> {
                        val formula = xmlEscape(trimmed.drop(1))
                        rowsXml.append("""<c r="$ref" s="2"><f>$formula</f></c>""")
                    }
                    isNumeric -> {
                        rowsXml.append("""<c r="$ref" s="0" t="n"><v>$trimmed</v></c>""")
                    }
                    else -> {
                        rowsXml.append("""<c r="$ref" s="0" t="inlineStr"><is><t>${xmlEscape(value)}</t></is></c>""")
                    }
                }
            }
            rowsXml.append("</row>")
            rowIndex++
        }
        rowsXml.append("</sheetData>")

        return """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              $colsXml
              $rowsXml
            </worksheet>
        """.trimIndent()
    }

    private fun excelColName(index: Int): String {
        var n = index
        val sb = StringBuilder()
        while (n >= 0) {
            sb.append(('A' + (n % 26)))
            n = (n / 26) - 1
        }
        return sb.reverse().toString()
    }

    private fun csvEscape(value: String): String {
        val needsQuotes = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        return if (needsQuotes) "\"${value.replace("\"", "\"\"")}\"" else value
    }

    // ---- Internal Helpers: DOCX ----

    private fun appendDocxSection(sb: StringBuilder, sec: JSONObject) {
        val heading = sec.optString("heading").ifBlank { sec.optString("title") }.trim()
        val level = sec.optInt("level", 1).coerceIn(1, 3)
        if (heading.isNotBlank()) {
            val style = when (level) {
                1 -> "Heading1"
                2 -> "Heading2"
                else -> "Heading3"
            }
            sb.append(docxParagraphXml(heading, style = style, spacingBefore = 200, spacingAfter = 100))
        }

        val text = sec.optString("text").trim()
        if (text.isNotBlank()) {
            text.split("\n").filter { it.isNotBlank() }.forEach { line ->
                sb.append(docxParagraphXml(line.trim()))
            }
        }

        val paragraphs = sec.optJSONArray("paragraphs")
        if (paragraphs != null) {
            for (i in 0 until paragraphs.length()) {
                val p = paragraphs.optString(i).trim()
                if (p.isNotBlank()) sb.append(docxParagraphXml(p))
            }
        }

        val bullets = sec.optJSONArray("bullets") ?: sec.optJSONArray("items")
        if (bullets != null) {
            for (i in 0 until bullets.length()) {
                val b = bullets.optString(i).trim()
                if (b.isNotBlank()) {
                    sb.append(docxParagraphXml("•  $b", indentLeft = 360, spacingAfter = 80))
                }
            }
        }

        val callout = sec.optString("callout").trim()
        if (callout.isNotBlank()) {
            sb.append(docxCalloutXml(callout))
        }

        val table = sec.optJSONObject("table")
        if (table != null) {
            sb.append(docxTableXml(table))
        }
    }

    private fun docxParagraphXml(
        text: String,
        style: String? = null,
        spacingBefore: Int = 0,
        spacingAfter: Int = 120,
        indentLeft: Int = 0,
        colorHex: String? = null
    ): String {
        val styleXml = if (style != null) """<w:pStyle w:val="$style"/>""" else ""
        val indXml = if (indentLeft > 0) """<w:ind w:left="$indentLeft"/>""" else ""
        val colorXml = if (colorHex != null) """<w:rPr><w:color w:val="$colorHex"/></w:rPr>""" else ""
        return """
            <w:p>
              <w:pPr>
                $styleXml
                <w:spacing w:before="$spacingBefore" w:after="$spacingAfter"/>
                $indXml
              </w:pPr>
              <w:r>$colorXml<w:t xml:space="preserve">${xmlEscape(text)}</w:t></w:r>
            </w:p>
        """.trimIndent()
    }

    private fun docxCalloutXml(text: String): String = """
        <w:p>
          <w:pPr>
            <w:pBdr>
              <w:left w:val="single" w:sz="18" w:space="10" w:color="2563EB"/>
            </w:pBdr>
            <w:shd w:val="clear" w:color="auto" w:fill="EFF6FF"/>
            <w:spacing w:before="120" w:after="160"/>
            <w:ind w:left="180" w:right="180"/>
          </w:pPr>
          <w:r><w:rPr><w:color w:val="1E3A8A"/></w:rPr><w:t xml:space="preserve">${xmlEscape(text)}</w:t></w:r>
        </w:p>
    """.trimIndent()

    private fun docxTableXml(table: JSONObject): String {
        val headers = jsonArrayToStrings(table.optJSONArray("headers") ?: table.optJSONArray("columns"))
        val rows = parseRowsArray(table.optJSONArray("rows"))
        if (headers.isEmpty() && rows.isEmpty()) return ""

        val sb = StringBuilder()
        sb.append(
            """
            <w:tbl>
              <w:tblPr>
                <w:tblW w:w="9638" w:type="dxa"/>
                <w:tblBorders>
                  <w:top w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>
                  <w:left w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>
                  <w:bottom w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>
                  <w:right w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>
                  <w:insideH w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>
                  <w:insideV w:val="single" w:sz="4" w:space="0" w:color="CBD5E1"/>
                </w:tblBorders>
              </w:tblPr>
            """.trimIndent()
        )
        if (headers.isNotEmpty()) {
            sb.append("<w:tr>")
            headers.forEach { h ->
                sb.append(
                    """
                    <w:tc>
                      <w:tcPr><w:shd w:val="clear" w:color="auto" w:fill="1E293B"/></w:tcPr>
                      <w:p><w:r><w:rPr><w:b/><w:color w:val="F8FAFC"/></w:rPr><w:t xml:space="preserve">${xmlEscape(h)}</w:t></w:r></w:p>
                    </w:tc>
                    """.trimIndent()
                )
            }
            sb.append("</w:tr>")
        }
        rows.forEach { row ->
            sb.append("<w:tr>")
            row.forEach { cell ->
                sb.append(
                    """
                    <w:tc>
                      <w:p><w:r><w:t xml:space="preserve">${xmlEscape(cell)}</w:t></w:r></w:p>
                    </w:tc>
                    """.trimIndent()
                )
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl>")
        sb.append(docxParagraphXml("", spacingAfter = 80))
        return sb.toString()
    }

    // ---- Internal Helpers: ICS & General ----

    private fun normalizeIcsDateTime(raw: String): String? {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        val dateOnly = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$").find(cleaned)
        if (dateOnly != null) {
            return "${dateOnly.groupValues[1]}${dateOnly.groupValues[2]}${dateOnly.groupValues[3]}"
        }
        val dateTime = Regex("^(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2})(?::(\\d{2}))?(Z)?$").find(cleaned)
        if (dateTime != null) {
            val sec = dateTime.groupValues[6].ifBlank { "00" }
            val z = dateTime.groupValues[7]
            return "${dateTime.groupValues[1]}${dateTime.groupValues[2]}${dateTime.groupValues[3]}T${dateTime.groupValues[4]}${dateTime.groupValues[5]}$sec$z"
        }
        val compact = cleaned.replace("-", "").replace(":", "")
        return compact.takeIf { it.matches(Regex("\\d{8}(T\\d{6}Z?)?")) }
    }

    private fun fallbackIcsEnd(dtStart: String): String {
        if (dtStart.length == 8) return dtStart
        val hour = dtStart.substring(9, 11).toIntOrNull() ?: 9
        val nextHour = ((hour + 1) % 24).toString().padStart(2, '0')
        return dtStart.substring(0, 9) + nextHour + dtStart.substring(11)
    }

    private fun formatIcsTimestamp(millis: Long): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.timeInMillis = millis
        return String.format(
            java.util.Locale.US,
            "%04d%02d%02dT%02d%02d%02dZ",
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH),
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
            cal.get(java.util.Calendar.SECOND)
        )
    }

    private fun icsEscape(text: String): String = text
        .replace("\\", "\\\\")
        .replace(";", "\\;")
        .replace(",", "\\,")
        .replace("\n", "\\n")

    private fun jsonArrayToStrings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val s = array.optString(i).trim()
            if (s.isNotEmpty()) list += s
        }
        return list
    }

    private fun xmlEscape(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '&' -> sb.append("&amp;")
                ch == '<' -> sb.append("&lt;")
                ch == '>' -> sb.append("&gt;")
                ch == '"' -> sb.append("&quot;")
                ch == '\'' -> sb.append("&apos;")
                Character.isHighSurrogate(ch) -> {
                    if (i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                        sb.append(ch).append(text[i + 1])
                        i++
                    }
                }
                Character.isLowSurrogate(ch) -> Unit
                ch == '\t' || ch == '\n' || ch == '\r' || ch.code >= 0x20 -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private fun ZipOutputStream.putTextEntry(name: String, content: String) {
        val clean = if (name.endsWith(".xml") || name.endsWith(".rels")) {
            content.trimStart()
        } else {
            content
        }
        putNextEntry(ZipEntry(name))
        write(clean.toByteArray(StandardCharsets.UTF_8))
        closeEntry()
    }

    // ---- Static OOXML Templates ----

    private val PPTX_ROOT_RELS = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/>
          <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>
          <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties" Target="docProps/app.xml"/>
        </Relationships>
    """.trimIndent()

    private val PPTX_SLIDE_MASTER_RELS = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
          <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/>
        </Relationships>
    """.trimIndent()

    private val PPTX_SLIDE_LAYOUT_RELS = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
        </Relationships>
    """.trimIndent()

    private val PPTX_SLIDE_LAYOUT_XML = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <p:sldLayout xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" type="blank" preserve="1">
          <p:cSld name="Blank">
            <p:spTree>
              <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
              <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
            </p:spTree>
          </p:cSld>
          <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>
        </p:sldLayout>
    """.trimIndent()

    private val PPTX_NOTES_MASTER_RELS = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/>
        </Relationships>
    """.trimIndent()

    private val PPTX_NOTES_MASTER_XML = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <p:notesMaster xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
          <p:cSld>
            <p:spTree>
              <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
              <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
            </p:spTree>
          </p:cSld>
          <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
          <p:notesStyle><a:defPPr><a:defRPr lang="ru-RU"/></a:defPPr></p:notesStyle>
        </p:notesMaster>
    """.trimIndent()

    private val PPTX_PRES_PROPS_XML = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <p:presentationPr xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"/>
    """.trimIndent()

    private val PPTX_VIEW_PROPS_XML = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <p:viewPr xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
          <p:normalViewPr><p:restoredLeft sz="15620"/><p:restoredTop sz="94660"/></p:normalViewPr>
        </p:viewPr>
    """.trimIndent()

    private val PPTX_TABLE_STYLES_XML = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <a:tblStyleLst xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" def="{5C22544A-7EE6-4342-B048-85BDC9FD1C3A}"/>
    """.trimIndent()

    private val XLSX_ROOT_RELS = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
        </Relationships>
    """.trimIndent()

    private val XLSX_STYLES_XML = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
          <fonts count="3">
            <font><sz val="11"/><name val="Calibri"/></font>
            <font><b/><sz val="11"/><color rgb="FFF8FAFC"/><name val="Calibri"/></font>
            <font><b/><sz val="11"/><color rgb="FF0F172A"/><name val="Calibri"/></font>
          </fonts>
          <fills count="3">
            <fill><patternFill patternType="none"/></fill>
            <fill><patternFill patternType="gray125"/></fill>
            <fill><patternFill patternType="solid"><fgColor rgb="FF1E293B"/></patternFill></fill>
          </fills>
          <borders count="2">
            <border><left/><right/><top/><bottom/><diagonal/></border>
            <border>
              <left style="thin"><color rgb="FFCBD5E1"/></left>
              <right style="thin"><color rgb="FFCBD5E1"/></right>
              <top style="thin"><color rgb="FFCBD5E1"/></top>
              <bottom style="thin"><color rgb="FFCBD5E1"/></bottom>
            </border>
          </borders>
          <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
          <cellXfs count="3">
            <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0"/>
            <xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1"/>
            <xf numFmtId="0" fontId="2" fillId="0" borderId="1" xfId="0" applyFont="1"/>
          </cellXfs>
        </styleSheet>
    """.trimIndent()

    private val DOCX_CONTENT_TYPES = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
          <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
          <Default Extension="xml" ContentType="application/xml"/>
          <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
          <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
        </Types>
    """.trimIndent()

    private val DOCX_ROOT_RELS = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
        </Relationships>
    """.trimIndent()

    private val DOCX_DOC_RELS = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>
    """.trimIndent()

    private val DOCX_STYLES_XML = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
          <w:style w:type="paragraph" w:default="1" w:styleId="Normal">
            <w:name w:val="Normal"/>
            <w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/><w:sz w:val="22"/><w:color w:val="1E293B"/></w:rPr>
          </w:style>
          <w:style w:type="paragraph" w:styleId="Title">
            <w:name w:val="Title"/>
            <w:basedOn w:val="Normal"/>
            <w:rPr><w:b/><w:sz w:val="44"/><w:color w:val="0F172A"/></w:rPr>
          </w:style>
          <w:style w:type="paragraph" w:styleId="Subtitle">
            <w:name w:val="Subtitle"/>
            <w:basedOn w:val="Normal"/>
            <w:rPr><w:sz w:val="24"/><w:color w:val="475569"/></w:rPr>
          </w:style>
          <w:style w:type="paragraph" w:styleId="Heading1">
            <w:name w:val="heading 1"/>
            <w:basedOn w:val="Normal"/>
            <w:rPr><w:b/><w:sz w:val="32"/><w:color w:val="0369A1"/></w:rPr>
          </w:style>
          <w:style w:type="paragraph" w:styleId="Heading2">
            <w:name w:val="heading 2"/>
            <w:basedOn w:val="Normal"/>
            <w:rPr><w:b/><w:sz w:val="26"/><w:color w:val="1E293B"/></w:rPr>
          </w:style>
          <w:style w:type="paragraph" w:styleId="Heading3">
            <w:name w:val="heading 3"/>
            <w:basedOn w:val="Normal"/>
            <w:rPr><w:b/><w:sz w:val="24"/><w:color w:val="334155"/></w:rPr>
          </w:style>
        </w:styles>
    """.trimIndent()
}
