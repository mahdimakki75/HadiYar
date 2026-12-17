package com.example

import com.example.webview.WebViewSupport
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WebViewSupportTest {

  @Test
  fun parseDataUri_decodesJsonUtf8Correctly() {
    val uri = "data:text/json;charset=utf-8,%7B%22app%22%3A%22ImamHadi_V3%22%2C%22plus%22%3A%22a%2Bb%22%7D"
    val parsed = WebViewSupport.parseDataUri(uri)
    assertNotNull(parsed)
    assertEquals("application/json", parsed!!.mimeType)
    val content = String(parsed.bytes, StandardCharsets.UTF_8)
    assertEquals("{\"app\":\"ImamHadi_V3\",\"plus\":\"a+b\"}", content)
  }

  @Test
  fun parseDataUri_decodesCsvWithPersianText() {
    val uri = "data:text/csv;charset=utf-8,%EF%BB%BF%D9%86%D8%A7%D9%85,%D8%AE%D8%A7%D9%86%D9%88%D8%A7%D8%AF%DA%AF%DB%8C"
    val parsed = WebViewSupport.parseDataUri(uri)
    assertNotNull(parsed)
    assertEquals("text/csv", parsed!!.mimeType)
    val content = String(parsed.bytes, StandardCharsets.UTF_8)
    assertTrue(content.contains("نام,خانوادگی"))
  }

  @Test
  fun extractFileName_preservesDownloadFilenameFromContentDisposition() {
    val fileName =
      WebViewSupport.extractFileName(
        url = "data:text/json;charset=utf-8,%7B%7D",
        contentDisposition = "attachment; filename=\"Backup_1405-09-25.json\"",
        mimeType = "application/json",
      )
    assertEquals("Backup_1405-09-25.json", fileName)
  }
}
