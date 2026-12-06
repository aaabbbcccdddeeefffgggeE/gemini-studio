package com.example

import com.example.export.OfficeExportEngine
import com.example.model.StudioCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OfficeExportEngineTest {

    private fun readZipEntries(bytes: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                result[entry.name] = zis.readBytes().toString(StandardCharsets.UTF_8)
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return result
    }

    @Test
    fun `buildPptxFromJson creates valid OOXML deck with slides and speaker notes`() {
        val json = """
            {
              "title": "AI Strategy 2026",
              "theme": { "bg": "#0F172A", "text": "#F8FAFC", "accent": "#38BDF8" },
              "slides": [
                { "layout": "cover", "title": "AI Strategy", "subtitle": "Q4 Roadmap" },
                { "layout": "content", "title": "Key Goals", "bullets": ["Speed", "Quality"], "notes": "Emphasize reliability" },
                { "layout": "two_col", "title": "Comparison", "left": ["Fast"], "right": ["Accurate"] }
              ]
            }
        """.trimIndent()

        val doc = OfficeExportEngine.buildPptxFromJson(json)
        assertNotNull(doc)
        doc!!
        assertEquals("AI_Strategy_2026.pptx", doc.fileName)
        assertEquals(OfficeExportEngine.MIME_PPTX, doc.mimeType)

        val entries = readZipEntries(doc.bytes)
        assertTrue(entries.containsKey("[Content_Types].xml"))
        assertTrue(entries.containsKey("ppt/presentation.xml"))
        assertTrue(entries.containsKey("ppt/slides/slide1.xml"))
        assertTrue(entries.containsKey("ppt/slides/slide2.xml"))
        assertTrue(entries.containsKey("ppt/slides/slide3.xml"))
        assertTrue(entries.containsKey("ppt/notesSlides/notesSlide2.xml"))
        assertTrue(entries["ppt/slides/slide2.xml"].orEmpty().contains("Key Goals"))
        assertTrue(entries["ppt/notesSlides/notesSlide2.xml"].orEmpty().contains("Emphasize reliability"))
    }

    @Test
    fun `buildPptxFromJson embeds image_base64 photo into slide media and rels`() {
        val samplePngDataUrl = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="
        val json = """
            {
              "title": "Rome History",
              "slides": [
                { "layout": "cover", "title": "Rome", "subtitle": "Eternal City" },
                { "layout": "content", "title": "Colosseum", "bullets": ["Built 80 AD"], "notes": "Note here", "image_base64": "$samplePngDataUrl" }
              ]
            }
        """.trimIndent()

        val doc = OfficeExportEngine.buildPptxFromJson(json)
        assertNotNull(doc)
        doc!!

        val entries = readZipEntries(doc.bytes)
        assertTrue(entries.containsKey("ppt/media/image2.png"))
        assertTrue(entries["[Content_Types].xml"].orEmpty().contains("Extension=\"png\" ContentType=\"image/png\""))
        assertTrue(entries["ppt/slides/_rels/slide2.xml.rels"].orEmpty().contains("Id=\"rId3\""))
        assertTrue(entries["ppt/slides/_rels/slide2.xml.rels"].orEmpty().contains("../media/image2.png"))
        assertTrue(entries["ppt/slides/slide2.xml"].orEmpty().contains("<p:pic>"))
        assertTrue(entries["ppt/slides/slide2.xml"].orEmpty().contains("r:embed=\"rId3\""))
        assertTrue(entries.containsKey("ppt/notesMasters/notesMaster1.xml"))
    }

    @Test
    fun `buildPptxFromJson produces well formed XML and valid OPC relationships across all parts`() {
        val samplePngDataUrl = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="
        val json = """
            {
              "title": "Проверка & Заголовок <тест>",
              "slides": [
                { "layout": "cover", "title": "Слайд 1\nПодстрока", "subtitle": "Обзор", "image_base64": "$samplePngDataUrl" },
                { "layout": "content", "title": "Тезисы", "bullets": ["Пункт & 1", "Пункт 2"], "notes": "Заметка 1\nСтрока 2" }
              ]
            }
        """.trimIndent()

        val doc = OfficeExportEngine.buildPptxFromJson(json)
        assertNotNull(doc)
        val entries = readZipEntries(doc!!.bytes)

        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val builder = factory.newDocumentBuilder()

        entries.forEach { (name, content) ->
            if (name.endsWith(".xml") || name.endsWith(".rels")) {
                assertTrue("Leading whitespace before <?xml in $name", content.startsWith("<?xml"))
                val parsed = builder.parse(ByteArrayInputStream(content.toByteArray(StandardCharsets.UTF_8)))
                assertNotNull("Failed to parse $name", parsed)

                if (name.endsWith(".rels")) {
                    val baseDir = name.substringBefore("_rels/", "").let { prefix ->
                        URI("/$prefix")
                    }
                    val relNodes = parsed.getElementsByTagName("Relationship")
                    for (idx in 0 until relNodes.length) {
                        val el = relNodes.item(idx) as org.w3c.dom.Element
                        val target = el.getAttribute("Target")
                        val resolved = baseDir.resolve(target).path.removePrefix("/")
                        assertTrue("Broken rel target in $name -> $resolved", entries.containsKey(resolved))
                    }
                }
            }
        }

        val xlsx = OfficeExportEngine.buildXlsxFromJson("""{"title":"T","sheets":[{"name":"S","columns":["A"],"rows":[[1]]}]}""")
        assertNotNull(xlsx)
        readZipEntries(xlsx!!.bytes).forEach { (name, content) ->
            if (name.endsWith(".xml") || name.endsWith(".rels")) {
                assertTrue("Leading whitespace in $name", content.startsWith("<?xml"))
                assertNotNull(builder.parse(ByteArrayInputStream(content.toByteArray(StandardCharsets.UTF_8))))
            }
        }

        val docx = OfficeExportEngine.buildWordFromJson("""{"title":"Doc","sections":[{"heading":"H1","paragraphs":["Body"]}]}""")
        assertNotNull(docx)
        readZipEntries(docx!!.bytes).forEach { (name, content) ->
            if (name.endsWith(".xml") || name.endsWith(".rels")) {
                assertTrue("Leading whitespace in $name", content.startsWith("<?xml"))
                assertNotNull(builder.parse(ByteArrayInputStream(content.toByteArray(StandardCharsets.UTF_8))))
            }
        }
    }

    @Test
    fun `buildPresentationPrompt builds complete SLIDES prompt with options`() {
        val theme = StudioCatalog.slideThemePresets.first()
        val prompt = StudioCatalog.buildPresentationPrompt(
            topic = "Космонавтика",
            slideCount = 10,
            theme = theme,
            tone = "Учебная",
            includeWikiPhotos = true,
            includeTwoColumns = true,
            includeSpeakerNotes = true
        )
        assertTrue(prompt.contains("Космонавтика"))
        assertTrue(prompt.contains("10 слайдов"))
        assertTrue(prompt.contains("[[SLIDES_START]]"))
        assertTrue(prompt.contains("[[SLIDES_END]]"))
        assertTrue(prompt.contains("image_query"))
        assertTrue(prompt.contains(theme.accentHex))
    }

    @Test
    fun `buildXlsxFromJson creates valid spreadsheet with numbers decimals and formulas`() {
        val json = """
            {
              "title": "Sales Budget",
              "sheets": [
                {
                  "name": "Q1",
                  "columns": ["Item", "Code", "Amount", "Tax"],
                  "rows": [
                    ["Hosting", "007", 1200, 0.5],
                    ["Domain", "008", 300, 0.25],
                    ["Total", "", "=SUM(C2:C3)", "=SUM(D2:D3)"]
                  ]
                }
              ]
            }
        """.trimIndent()

        val doc = OfficeExportEngine.buildXlsxFromJson(json)
        assertNotNull(doc)
        doc!!
        assertEquals("Sales_Budget.xlsx", doc.fileName)

        val entries = readZipEntries(doc.bytes)
        assertTrue(entries.containsKey("xl/workbook.xml"))
        val sheetXml = entries["xl/worksheets/sheet1.xml"].orEmpty()
        assertTrue(sheetXml.contains("<f>SUM(C2:C3)</f>"))
        assertTrue(sheetXml.contains("<v>1200</v>"))
        assertTrue(sheetXml.contains("<v>0.5</v>"))
        assertTrue(sheetXml.contains("<t>007</t>"))
    }

    @Test
    fun `buildWordFromJson creates valid docx with headings bullets callout and table`() {
        val json = """
            {
              "title": "Project Spec",
              "subtitle": "Version 1.0",
              "sections": [
                {
                  "heading": "Overview",
                  "level": 1,
                  "paragraphs": ["Detailed engineering overview."],
                  "bullets": ["Offline export", "Material 3"],
                  "callout": "Important note",
                  "table": {
                    "headers": ["Module", "Format"],
                    "rows": [["Slides", "PPTX"], ["Excel", "XLSX"]]
                  }
                }
              ]
            }
        """.trimIndent()

        val doc = OfficeExportEngine.buildWordFromJson(json)
        assertNotNull(doc)
        doc!!
        assertEquals("Project_Spec.docx", doc.fileName)

        val entries = readZipEntries(doc.bytes)
        assertTrue(entries.containsKey("word/document.xml"))
        val docXml = entries["word/document.xml"].orEmpty()
        assertTrue(docXml.contains("Project Spec"))
        assertTrue(docXml.contains("Detailed engineering overview."))
        assertTrue(docXml.contains("Important note"))
        assertTrue(docXml.contains("PPTX"))
    }

    @Test
    fun `buildCalendarIcsFromJson creates valid RFC 5545 calendar`() {
        val json = """
            {
              "title": "Sprint Plan",
              "events": [
                {
                  "title": "Kickoff",
                  "start": "2026-12-05T10:00",
                  "end": "2026-12-05T11:30",
                  "location": "Room A",
                  "description": "Initial sync"
                }
              ]
            }
        """.trimIndent()

        val doc = OfficeExportEngine.buildCalendarIcsFromJson(json)
        assertNotNull(doc)
        doc!!
        assertEquals("Sprint_Plan.ics", doc.fileName)
        val ics = doc.bytes.toString(StandardCharsets.UTF_8)
        assertTrue(ics.contains("BEGIN:VCALENDAR"))
        assertTrue(ics.contains("BEGIN:VEVENT"))
        assertTrue(ics.contains("DTSTART:20261205T100000"))
        assertTrue(ics.contains("SUMMARY:Kickoff"))
        assertTrue(ics.contains("END:VCALENDAR"))
    }

    @Test
    fun `buildTasksMarkdownFromJson creates checklist markdown`() {
        val json = """
            {
              "title": "Launch Checklist",
              "items": [
                { "text": "Build APK", "done": true, "category": "Release", "priority": "High" },
                { "text": "Test modules", "done": false }
              ]
            }
        """.trimIndent()

        val doc = OfficeExportEngine.buildTasksMarkdownFromJson(json)
        assertNotNull(doc)
        doc!!
        assertEquals("Launch_Checklist.md", doc.fileName)
        val md = doc.bytes.toString(StandardCharsets.UTF_8)
        assertTrue(md.contains("# Launch Checklist"))
        assertTrue(md.contains("- [x] Build APK"))
        assertTrue(md.contains("- [ ] Test modules"))
    }
}
