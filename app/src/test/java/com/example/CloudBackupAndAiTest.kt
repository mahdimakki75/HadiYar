package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.ai.FirebaseAiService
import com.example.ai.GeminiModelOption
import com.example.ai.GeminiPrecisionOption
import com.example.backup.CloudBackupRepository
import com.example.webview.WebViewSupport
import com.google.firebase.ai.type.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
  fun geminiFailoverChain_includesAlternateFreeModelsForEveryPrimary() {
    assertEquals(
      listOf(GeminiModelOption.HYDROGEN, GeminiModelOption.FLASH_LITE, GeminiModelOption.FLASH),
      FirebaseAiService.failoverChainFor(GeminiModelOption.HYDROGEN),
    )
    assertEquals(
      listOf(GeminiModelOption.FLASH_LITE, GeminiModelOption.FLASH, GeminiModelOption.HYDROGEN),
      FirebaseAiService.failoverChainFor(GeminiModelOption.FLASH_LITE),
    )
    assertEquals(
      listOf(GeminiModelOption.FLASH, GeminiModelOption.FLASH_LITE, GeminiModelOption.HYDROGEN),
      FirebaseAiService.failoverChainFor(GeminiModelOption.FLASH),
    )
    assertEquals(
      listOf(
        GeminiModelOption.ARGON,
        GeminiModelOption.HYDROGEN,
        GeminiModelOption.FLASH_LITE,
        GeminiModelOption.FLASH,
      ),
      FirebaseAiService.failoverChainFor(GeminiModelOption.ARGON),
    )
  }

  @Test
  fun geminiTransientErrorDetection_failsOverOnHighDemandAndBlocksNonRetryable403() {
    val highDemandMsg =
      "This model is currently experiencing high demand. Spikes in demand are usually temporary. Please try again later."
    assertTrue(FirebaseAiService.isTransientErrorMessage(highDemandMsg))
    assertTrue(FirebaseAiService.isTransientErrorMessage("HTTP 503 Service Unavailable"))
    assertTrue(FirebaseAiService.isTransientErrorMessage("HTTP 429 RESOURCE_EXHAUSTED"))

    assertFalse(FirebaseAiService.isTransientErrorMessage("HTTP 403 App Check token invalid"))
    assertFalse(FirebaseAiService.isTransientErrorMessage("HTTP 400 Invalid Argument"))
    assertTrue(FirebaseAiService.isNonRetryableMessage("PERMISSION_DENIED: App Check failed"))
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
