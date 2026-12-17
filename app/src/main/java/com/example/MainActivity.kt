package com.example

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import com.example.webview.WebViewSupport

class MainActivity : ComponentActivity() {

  private var webViewRef: WebView? = null
  private var filePathCallback: ValueCallback<Array<Uri>>? = null
  private var pendingLegacySaveBytes: ByteArray? = null
  private var pendingLegacySaveName: String? = null
  private var onThemeUpdated: ((Boolean) -> Unit)? = null

  private val imagePickerLauncher =
    registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      val callback = filePathCallback
      filePathCallback = null
      if (uri != null) {
        callback?.onReceiveValue(arrayOf(uri))
      } else {
        callback?.onReceiveValue(null)
      }
    }

  private val documentPickerLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      val callback = filePathCallback
      filePathCallback = null
      if (uri != null) {
        callback?.onReceiveValue(arrayOf(uri))
      } else {
        callback?.onReceiveValue(null)
      }
    }

  private val legacyCreateDocumentLauncher =
    registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
      val bytes = pendingLegacySaveBytes
      val name = pendingLegacySaveName ?: "export"
      pendingLegacySaveBytes = null
      pendingLegacySaveName = null

      if (uri != null && bytes != null) {
        try {
          contentResolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
            out.flush()
          }
          Toast.makeText(
              this,
              getString(R.string.download_saved_toast, name),
              Toast.LENGTH_LONG,
            )
            .show()
        } catch (_: Exception) {
          Toast.makeText(this, getString(R.string.download_failed_toast), Toast.LENGTH_SHORT).show()
        }
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val lightBgArgb = Color(0xFFF8FAFC).toArgb()
    val darkBgArgb = Color(0xFF000000).toArgb()

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.light(lightBgArgb, lightBgArgb),
      navigationBarStyle = SystemBarStyle.light(lightBgArgb, lightBgArgb),
    )

    setContent {
      val systemDark = isSystemInDarkTheme()
      var isDarkTheme by remember { mutableStateOf(systemDark) }

      DisposableEffect(Unit) {
        onThemeUpdated = { dark ->
          runOnUiThread {
            isDarkTheme = dark
          }
        }
        onDispose {
          onThemeUpdated = null
        }
      }

      LaunchedEffect(isDarkTheme) {
        if (isDarkTheme) {
          enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(darkBgArgb),
            navigationBarStyle = SystemBarStyle.dark(darkBgArgb),
          )
        } else {
          enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(lightBgArgb, lightBgArgb),
            navigationBarStyle = SystemBarStyle.light(lightBgArgb, lightBgArgb),
          )
        }
      }

      BackHandler {
        val webView = webViewRef
        if (webView == null) {
          finish()
          return@BackHandler
        }
        if (webView.canGoBack()) {
          webView.goBack()
          return@BackHandler
        }
        webView.evaluateJavascript(WebViewSupport.HANDLE_BACK_JS) { result ->
          val cleaned = result?.trim('"')
          if (cleaned == "exit") {
            finish()
          }
        }
      }

      val containerBg = if (isDarkTheme) Color.Black else Color(0xFFF8FAFC)

      Box(
        modifier =
          Modifier.fillMaxSize()
            .background(containerBg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag("main_webview_container"),
      ) {
        AndroidView(
          modifier = Modifier.fillMaxSize().testTag("main_webview"),
          factory = { context -> createConfiguredWebView(context) },
        )
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createConfiguredWebView(context: android.content.Context): WebView {
    return WebView(context).apply {
      layoutParams =
        ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT,
        )
      setLayerType(View.LAYER_TYPE_HARDWARE, null)
      overScrollMode = View.OVER_SCROLL_NEVER

      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        allowFileAccess = true
        allowContentAccess = true
        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        loadsImagesAutomatically = true
        mediaPlaybackRequiresUserGesture = false
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportZoom(false)
        builtInZoomControls = false
        displayZoomControls = false
        cacheMode = WebSettings.LOAD_DEFAULT
      }

      val webView = this
      CookieManager.getInstance().apply {
        setAcceptCookie(true)
        setAcceptThirdPartyCookies(webView, true)
      }

      addJavascriptInterface(
        object {
          @JavascriptInterface
          fun onThemeChanged(isDark: Boolean) {
            onThemeUpdated?.invoke(isDark)
          }
        },
        "AndroidBridge",
      )

      webViewClient =
        object : WebViewClient() {
          override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
          ): WebResourceResponse? {
            val url = request?.url ?: return super.shouldInterceptRequest(view, request)
            if (url.host == WebViewSupport.LOCAL_APP_HOST) {
              val assetPath = url.path?.removePrefix("/assets/")?.trimStart('/') ?: ""
              if (assetPath == "index.html") {
                return try {
                  val stream = context.assets.open("index.html")
                  WebResourceResponse("text/html", "UTF-8", stream)
                } catch (_: Exception) {
                  super.shouldInterceptRequest(view, request)
                }
              }
            }
            return super.shouldInterceptRequest(view, request)
          }

          override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
          ): Boolean {
            val uri = request?.url ?: return false
            val scheme = uri.scheme?.lowercase() ?: ""

            if (scheme == "tel") {
              launchExternalIntent(Intent(Intent.ACTION_DIAL, uri), R.string.no_dialer_toast)
              return true
            }

            if (scheme == "mailto" || scheme == "sms" || scheme == "smsto") {
              launchExternalIntent(Intent(Intent.ACTION_VIEW, uri), R.string.no_dialer_toast)
              return true
            }

            if (uri.host == WebViewSupport.LOCAL_APP_HOST) {
              return false
            }

            if (scheme == "http" || scheme == "https") {
              launchExternalIntent(Intent(Intent.ACTION_VIEW, uri), R.string.no_file_picker_toast)
              return true
            }

            return false
          }

          override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            view?.evaluateJavascript(WebViewSupport.THEME_OBSERVER_JS, null)
          }
        }

      webChromeClient =
        object : WebChromeClient() {
          override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?,
          ): Boolean {
            this@MainActivity.filePathCallback?.onReceiveValue(null)
            this@MainActivity.filePathCallback = filePathCallback

            val acceptTypes =
              fileChooserParams?.acceptTypes?.map { it.trim().lowercase() }?.filter {
                it.isNotEmpty()
              } ?: emptyList()

            val isImageRequest =
              acceptTypes.isNotEmpty() &&
                acceptTypes.all { type ->
                  type.startsWith("image/") ||
                    type in listOf(".png", ".jpg", ".jpeg", ".webp", ".gif")
                }

            return try {
              if (isImageRequest) {
                imagePickerLauncher.launch(
                  PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
              } else {
                documentPickerLauncher.launch(arrayOf("*/*"))
              }
              true
            } catch (_: ActivityNotFoundException) {
              this@MainActivity.filePathCallback?.onReceiveValue(null)
              this@MainActivity.filePathCallback = null
              Toast.makeText(
                  this@MainActivity,
                  getString(R.string.no_file_picker_toast),
                  Toast.LENGTH_SHORT,
                )
                .show()
              false
            }
          }
        }

      setDownloadListener(
        DownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
          if (url.startsWith("data:", ignoreCase = true)) {
            val parsed = WebViewSupport.parseDataUri(url)
            if (parsed == null) {
              Toast.makeText(
                  this@MainActivity,
                  getString(R.string.download_failed_toast),
                  Toast.LENGTH_SHORT,
                )
                .show()
              return@DownloadListener
            }

            val fileName =
              WebViewSupport.extractFileName(url, contentDisposition, parsed.mimeType)

            WebViewSupport.saveBytesToDownloads(
              context = this@MainActivity,
              fileName = fileName,
              mimeType = parsed.mimeType,
              bytes = parsed.bytes,
              onSuccess = { savedName ->
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.download_saved_toast, savedName),
                    Toast.LENGTH_LONG,
                  )
                  .show()
              },
              onFailure = {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.download_failed_toast),
                    Toast.LENGTH_SHORT,
                  )
                  .show()
              },
              onNeedLegacySave = { legacyName, _, legacyBytes ->
                pendingLegacySaveName = legacyName
                pendingLegacySaveBytes = legacyBytes
                try {
                  legacyCreateDocumentLauncher.launch(legacyName)
                } catch (_: ActivityNotFoundException) {
                  pendingLegacySaveName = null
                  pendingLegacySaveBytes = null
                  Toast.makeText(
                      this@MainActivity,
                      getString(R.string.no_file_picker_toast),
                      Toast.LENGTH_SHORT,
                    )
                    .show()
                }
              },
            )
          } else {
            try {
              val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
              val request =
                DownloadManager.Request(Uri.parse(url)).apply {
                  setMimeType(mimetype)
                  addRequestHeader("User-Agent", userAgent)
                  setTitle(fileName)
                  setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED,
                  )
                  setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
              val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
              dm.enqueue(request)
              Toast.makeText(
                  this@MainActivity,
                  getString(R.string.download_saved_toast, fileName),
                  Toast.LENGTH_LONG,
                )
                .show()
            } catch (_: Exception) {
              Toast.makeText(
                  this@MainActivity,
                  getString(R.string.download_failed_toast),
                  Toast.LENGTH_SHORT,
                )
                .show()
            }
          }
        },
      )

      webViewRef = this
      loadUrl(WebViewSupport.LOCAL_APP_URL)
    }
  }

  private fun launchExternalIntent(intent: Intent, fallbackToastResId: Int) {
    try {
      startActivity(intent)
    } catch (_: ActivityNotFoundException) {
      Toast.makeText(this, getString(fallbackToastResId), Toast.LENGTH_SHORT).show()
    }
  }

  override fun onDestroy() {
    webViewRef?.apply {
      stopLoading()
      destroy()
    }
    webViewRef = null
    super.onDestroy()
  }
}
