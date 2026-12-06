package com.example

import com.example.ui.webview.decodePercentEncodedUtf8
import org.junit.Assert.assertEquals
import org.junit.Test

class StudioDownloadUtilsTest {

    @Test
    fun `decodePercentEncodedUtf8 preserves literal plus and unescaped percent in SVG`() {
        val raw = "%3Csvg%20width=%22100%%22%3E%3Ctext%3EA+B%20100%25%20%D0%9A%D0%B8%D1%82%D0%B0%D0%B9%3C/text%3E%3C/svg%3E"
        val decoded = decodePercentEncodedUtf8(raw).toString(Charsets.UTF_8)
        assertEquals("<svg width=\"100%\"><text>A+B 100% Китай</text></svg>", decoded)
    }
}
