package com.example.webview

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebResourceResponse
import java.io.IOException
import java.nio.charset.StandardCharsets

data class ParsedDataUri(
  val mimeType: String,
  val bytes: ByteArray,
)

object WebViewSupport {

  const val LOCAL_APP_HOST = "appassets.androidplatform.net"
  const val LOCAL_APP_URL = "https://$LOCAL_APP_HOST/assets/index.html"

  fun resolveAssetMimeType(assetPath: String): Pair<String, String?> {
    val ext = assetPath.substringAfterLast('.', "").lowercase()
    return when (ext) {
      "html", "htm" -> "text/html" to "UTF-8"
      "js", "mjs" -> "application/javascript" to "UTF-8"
      "css" -> "text/css" to "UTF-8"
      "json" -> "application/json" to "UTF-8"
      "svg" -> "image/svg+xml" to "UTF-8"
      "woff2" -> "font/woff2" to null
      "woff" -> "font/woff" to null
      "ttf" -> "font/ttf" to null
      "otf" -> "font/otf" to null
      "png" -> "image/png" to null
      "jpg", "jpeg" -> "image/jpeg" to null
      "webp" -> "image/webp" to null
      "gif" -> "image/gif" to null
      else -> "application/octet-stream" to null
    }
  }

  fun openLocalAssetResponse(context: Context, rawPath: String?): WebResourceResponse? {
    val cleaned =
      rawPath
        ?.substringBefore('?')
        ?.substringBefore('#')
        ?.removePrefix("/assets/")
        ?.trimStart('/')
        ?: return null

    if (cleaned.isBlank() || cleaned.contains("..")) return null

    return try {
      val stream = context.assets.open(cleaned)
      val (mime, encoding) = resolveAssetMimeType(cleaned)
      WebResourceResponse(
        mime,
        encoding,
        200,
        "OK",
        mapOf("Cache-Control" to "public, max-age=31536000"),
        stream,
      )
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Parses a `data:` URI (both URL-encoded and `;base64,` payloads) into MIME type + raw bytes.
   */
  fun parseDataUri(dataUri: String): ParsedDataUri? {
    if (!dataUri.startsWith("data:", ignoreCase = true)) return null
    val commaIndex = dataUri.indexOf(',')
    if (commaIndex <= 4) return null

    val header = dataUri.substring(5, commaIndex)
    val payload = dataUri.substring(commaIndex + 1)

    val headerParts = header.split(";").map { it.trim() }.filter { it.isNotEmpty() }
    val isBase64 = headerParts.any { it.equals("base64", ignoreCase = true) }
    val mimeType =
      headerParts
        .firstOrNull { !it.equals("base64", ignoreCase = true) && !it.startsWith("charset=", true) }
        ?: "application/octet-stream"

    val bytes =
      if (isBase64) {
        Base64.decode(payload, Base64.DEFAULT)
      } else {
        // Uri.decode handles %XX UTF-8 sequences without corrupting literal '+' characters
        Uri.decode(payload).toByteArray(StandardCharsets.UTF_8)
      }

    return ParsedDataUri(mimeType = normalizeExportMimeType(mimeType), bytes = bytes)
  }

  fun normalizeExportMimeType(rawMime: String): String {
    return when {
      rawMime.equals("text/json", ignoreCase = true) -> "application/json"
      rawMime.contains("json", ignoreCase = true) -> "application/json"
      rawMime.contains("csv", ignoreCase = true) -> "text/csv"
      else -> rawMime
    }
  }

  /**
   * Extracts a clean file name from Content-Disposition (including UTF-8 encoded filenames)
   * or falls back to an appropriate `.json` / `.csv` name.
   */
  fun extractFileName(
    url: String,
    contentDisposition: String?,
    mimeType: String?,
  ): String {
    if (!contentDisposition.isNullOrBlank()) {
      val utf8Regex = Regex("filename\\*=(?:UTF-8|utf-8)''([^;\\r\\n]+)")
      utf8Regex.find(contentDisposition)?.groupValues?.getOrNull(1)?.let { encoded ->
        val decoded = Uri.decode(encoded).trim().trim('"')
        if (decoded.isNotBlank()) return sanitizeFileName(decoded)
      }

      val plainRegex = Regex("filename=\"?([^\";\\r\\n]+)\"?")
      plainRegex.find(contentDisposition)?.groupValues?.getOrNull(1)?.let { raw ->
        val decoded = Uri.decode(raw).trim()
        if (decoded.isNotBlank()) return sanitizeFileName(decoded)
      }
    }

    val normalizedMime = normalizeExportMimeType(mimeType ?: "")
    if (url.startsWith("data:", ignoreCase = true)) {
      return when {
        normalizedMime == "application/json" || url.contains("text/json", true) ->
          "Backup_${System.currentTimeMillis()}.json"
        normalizedMime == "text/csv" || url.contains("text/csv", true) ->
          "Members_${System.currentTimeMillis()}.csv"
        else -> {
          val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(normalizedMime) ?: "bin"
          "Export_${System.currentTimeMillis()}.$ext"
        }
      }
    }

    return sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, normalizedMime))
  }

  private fun sanitizeFileName(name: String): String {
    return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank {
      "Download_${System.currentTimeMillis()}"
    }
  }

  /**
   * Saves bytes directly into the device's public Downloads folder using MediaStore on Android 10+
   * (zero permissions required). On Android 7-9, delegates to Storage Access Framework CreateDocument.
   */
  fun saveBytesToDownloads(
    context: Context,
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
    onSuccess: (String) -> Unit,
    onFailure: () -> Unit,
    onNeedLegacySave: (fileName: String, mimeType: String, bytes: ByteArray) -> Unit,
  ) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val resolver = context.contentResolver
      val values =
        ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, fileName)
          put(MediaStore.Downloads.MIME_TYPE, normalizeExportMimeType(mimeType))
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
          put(MediaStore.Downloads.IS_PENDING, 1)
        }

      val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
      val itemUri = resolver.insert(collection, values)
      if (itemUri == null) {
        onFailure()
        return
      }

      try {
        resolver.openOutputStream(itemUri)?.use { out ->
          out.write(bytes)
          out.flush()
        } ?: throw IOException("Unable to open output stream")

        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(itemUri, values, null, null)
        onSuccess(fileName)
      } catch (_: Exception) {
        resolver.delete(itemUri, null, null)
        onFailure()
      }
    } else {
      onNeedLegacySave(fileName, normalizeExportMimeType(mimeType), bytes)
    }
  }

  /**
   * Injects a lightweight observer in the WebView to mirror HTML light/dark mode
   * changes to Android system bars without altering the underlying HTML file.
   */
  val THEME_OBSERVER_JS =
    """
    (function() {
      if (window.__androidThemeObserverAttached) {
        if (window.AndroidBridge && window.AndroidBridge.onThemeChanged) {
          window.AndroidBridge.onThemeChanged(document.documentElement.classList.contains('dark'));
        }
        return;
      }
      window.__androidThemeObserverAttached = true;
      var notifyTheme = function() {
        var isDark = document.documentElement.classList.contains('dark');
        if (window.AndroidBridge && window.AndroidBridge.onThemeChanged) {
          window.AndroidBridge.onThemeChanged(isDark);
        }
      };
      notifyTheme();
      var observer = new MutationObserver(notifyTheme);
      observer.observe(document.documentElement, { attributes: true, attributeFilter: ['class'] });
    })();
    """
      .trimIndent()

  /**
   * Gracefully steps back through open modals and sub-tabs before allowing app exit.
   * Returns "handled" if an in-app modal/tab was closed, or "exit" when at root.
   */
  val HANDLE_BACK_JS =
    """
    (function() {
      var isVisible = function(id) {
        var el = document.getElementById(id);
        return el && !el.classList.contains('hidden');
      };

      if (isVisible('imageViewerModal')) { closeImageViewer(); return 'handled'; }
      if (isVisible('customDialog')) {
        var noBtn = document.getElementById('cd_no');
        var okBtn = document.getElementById('cd_ok');
        if (noBtn) noBtn.click(); else if (okBtn) okBtn.click();
        return 'handled';
      }
      if (isVisible('mentorPinModal')) { closeMentorPinModal(); return 'handled'; }
      if (isVisible('surnameInquiryModal')) { closeSurnameInquiryModal(); return 'handled'; }
      if (isVisible('testReportModal')) { closeTestReportModal(); return 'handled'; }
      if (isVisible('proAttDetailModal')) { closeProAttDetailModal(); return 'handled'; }
      if (isVisible('profileScoreModal')) { closeProfileScoreModal(); return 'handled'; }
      if (isVisible('addStudentModal')) { closeAddStudentModal(); return 'handled'; }
      if (isVisible('evalMemberModal')) { closeEvaluateMemberModal(); return 'handled'; }
      if (isVisible('catEditModal')) { closeCategoryEdit(); return 'handled'; }
      if (isVisible('textRestoreModal')) { closeTextRestoreModal(); return 'handled'; }
      if (isVisible('evalListModal')) { closeEvaluateListModal(); return 'handled'; }
      if (isVisible('activityModal')) { closeActivityModal(); return 'handled'; }
      if (isVisible('scoreCalcModal')) { closeScoreCalcModal(); return 'handled'; }
      if (isVisible('syncModal')) { closeSyncModal(); return 'handled'; }
      if (isVisible('catManagerModal')) { closeCategoryManager(); return 'handled'; }
      if (isVisible('editStaticModal')) { closeEditStaticModal(); return 'handled'; }
      if (isVisible('updateModal')) { closeUpdateModal(); return 'handled'; }

      var mainApp = document.getElementById('mainApp');
      if (!mainApp || mainApp.classList.contains('hidden')) {
        return 'exit';
      }

      if (isVisible('tab-test')) { openProfile(currentStudentId); return 'handled'; }
      if (isVisible('tab-profile')) { switchTab('studentList'); return 'handled'; }
      if (isVisible('tab-sessionDetail')) { switchTab('attendance'); return 'handled'; }
      if (isVisible('tab-dashboard') || isVisible('tab-scores') || isVisible('tab-studentList') || isVisible('tab-aiPanel')) {
        switchTab('attendance');
        return 'handled';
      }
      return 'exit';
    })();
    """
      .trimIndent()
}
