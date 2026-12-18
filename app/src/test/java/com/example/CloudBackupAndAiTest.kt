package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.ai.GeminiModelOption
import com.example.ai.GeminiPrecisionOption
import com.example.backup.CloudBackupRepository
import com.example.webview.WebViewSupport
import com.google.firebase.ai.type.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudBackupAndAiTest {

  @Test
  fun offlineAssetResolution_servesBundledCssJsAndFontsAndBlocksTraversal() {
    val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    val htmlResp = WebViewSupport.openLocalAssetResponse(ctx, "/assets/index.html")
    assertNotNull(htmlResp)
    assertEquals("text/html", htmlResp!!.mimeType)

    val twResp = WebViewSupport.openLocalAssetResponse(ctx, "/assets/vendor/tailwindcss.js")
    assertNotNull(twResp)
    assertEquals("application/javascript", twResp!!.mimeType)

    val fontResp =
      WebViewSupport.openLocalAssetResponse(
        ctx,
        "/assets/vendor/vazirmatn/fonts/webfonts/Vazirmatn-Regular.woff2",
      )
    assertNotNull(fontResp)
    assertEquals("font/woff2", fontResp!!.mimeType)

    assertNull(WebViewSupport.openLocalAssetResponse(ctx, "/assets/../secret.txt"))
  }

  @Test
  fun geminiThinkingLevelMapping_neverUsesMinimalOnUnsupportedModels() {
    assertEquals(
      ThinkingLevel.LOW,
      GeminiPrecisionOption.FAST.resolveThinkingLevel(GeminiModelOption.HYDROGEN),
    )
    assertEquals(
      ThinkingLevel.LOW,
      GeminiPrecisionOption.FAST.resolveThinkingLevel(GeminiModelOption.FLASH),
    )
    assertEquals(
      ThinkingLevel.LOW,
      GeminiPrecisionOption.FAST.resolveThinkingLevel(GeminiModelOption.ARGON),
    )
    assertEquals(
      ThinkingLevel.MINIMAL,
      GeminiPrecisionOption.FAST.resolveThinkingLevel(GeminiModelOption.FLASH_LITE),
    )
    assertEquals(
      ThinkingLevel.HIGH,
      GeminiPrecisionOption.HIGH.resolveThinkingLevel(GeminiModelOption.HYDROGEN),
    )
  }

  @Test
  fun cloudBackupCompression_roundTripsPersianPayloadLosslessly() {
    val sampleJson =
      """{"students":[{"id":1,"firstName":"مهدی","lName":"علوی","mentorNotes":[{"date":"1405/09/25","text":"عالی در مکبری"}]}],"attDb":{"categories":[],"sessions":[]}}"""

    val compressed = CloudBackupRepository.gzipAndBase64(sampleJson)
    val restored = CloudBackupRepository.gunzipFromBase64(compressed)
    assertEquals(sampleJson, restored)
    assertEquals(64, CloudBackupRepository.sha256(sampleJson).length)
  }
}
