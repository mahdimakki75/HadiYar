package com.example

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.ai.FirebaseAiService
import com.example.auth.GoogleSignInHelper
import com.example.backup.BackupStatusSnapshot
import com.example.backup.BackupSyncCoordinator
import com.example.backup.BackupSyncState
import com.example.backup.CloudBackupRepository
import com.example.firebase.configureAppCheck
import com.example.webview.WebViewSupport
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : ComponentActivity() {

  private var webViewRef: WebView? = null
  private var filePathCallback: ValueCallback<Array<Uri>>? = null
  private var pendingLegacySaveBytes: ByteArray? = null
  private var pendingLegacySaveName: String? = null
  private var onThemeUpdated: ((Boolean) -> Unit)? = null
  private var networkCallbackRegistered = false
  private var authListener: FirebaseAuth.AuthStateListener? = null

  private val cloudBackupRepository by lazy { CloudBackupRepository(applicationContext) }

  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        BackupSyncCoordinator.flushPendingIfConnected(applicationContext)
        pushCloudStatusToWebView()
      }

      override fun onLost(network: Network) {
        BackupSyncCoordinator.refreshStatus(applicationContext)
        pushCloudStatusToWebView()
      }

      override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
        if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
          BackupSyncCoordinator.flushPendingIfConnected(applicationContext)
        } else {
          BackupSyncCoordinator.refreshStatus(applicationContext)
        }
        pushCloudStatusToWebView()
      }
    }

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
    configureAppCheck(this, intent)

    val lightBgArgb = Color(0xFFF8FAFC).toArgb()
    val darkBgArgb = Color(0xFF000000).toArgb()

    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.light(lightBgArgb, lightBgArgb),
      navigationBarStyle = SystemBarStyle.light(lightBgArgb, lightBgArgb),
    )

    BackupSyncCoordinator.refreshStatus(applicationContext)
    registerCloudObservers()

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

  private fun registerCloudObservers() {
    val auth = Firebase.auth
    val listener =
      FirebaseAuth.AuthStateListener {
        BackupSyncCoordinator.refreshStatus(applicationContext)
        pushCloudStatusToWebView()
      }
    authListener = listener
    auth.addAuthStateListener(listener)

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        BackupSyncCoordinator.status.collect { snapshot ->
          pushCloudStatusToWebView(snapshot)
        }
      }
    }

    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    if (cm != null && !networkCallbackRegistered) {
      val request =
        NetworkRequest.Builder()
          .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
          .build()
      try {
        cm.registerNetworkCallback(request, networkCallback)
        networkCallbackRegistered = true
      } catch (_: Exception) {
      }
    }
  }

  override fun onResume() {
    super.onResume()
    BackupSyncCoordinator.flushPendingIfConnected(applicationContext)
    pushCloudStatusToWebView()
  }

  private fun buildCloudStatusJson(
    statusSnapshot: BackupStatusSnapshot = BackupSyncCoordinator.status.value,
  ): String {
    val user = Firebase.auth.currentUser
    val online = BackupSyncCoordinator.isInternetConnected(applicationContext)
    val hasPending = cloudBackupRepository.hasPendingBackupFor(user?.uid)
    val lastSyncMs =
      if (statusSnapshot.lastSyncMs > 0L) {
        statusSnapshot.lastSyncMs
      } else {
        cloudBackupRepository.getLastSyncSuccessMs(user?.uid)
      }

    val effectiveState =
      when {
        user == null -> BackupSyncState.SIGNED_OUT
        statusSnapshot.state == BackupSyncState.SYNCING -> BackupSyncState.SYNCING
        hasPending && !online -> BackupSyncState.WAITING_FOR_INTERNET
        statusSnapshot.state == BackupSyncState.ERROR -> BackupSyncState.ERROR
        else -> BackupSyncState.IDLE_SYNCED
      }

    return JSONObject()
      .apply {
        put("signedIn", user != null)
        put("uid", user?.uid ?: "")
        put("email", user?.email ?: "")
        put("displayName", user?.displayName ?: "")
        put("online", online)
        put("hasPending", hasPending)
        put("lastSyncMs", lastSyncMs)
        put("state", effectiveState.name)
        put("errorMessage", statusSnapshot.errorMessage ?: "")
      }
      .toString()
  }

  private fun pushCloudStatusToWebView(
    snapshot: BackupStatusSnapshot = BackupSyncCoordinator.status.value,
    shouldSyncOnNewAuth: Boolean = false,
  ) {
    val json = buildCloudStatusJson(snapshot)
    runOnUiThread {
      webViewRef?.evaluateJavascript(
        "window.__onCloudAuthUpdated && window.__onCloudAuthUpdated($json, $shouldSyncOnNewAuth);",
        null,
      )
    }
  }

  private fun pushCloudRestoreToWebView(
    payloadJson: String,
    email: String,
    revision: Long,
    studentCount: Int,
    sessionCount: Int,
    activityCount: Int,
    isAutoLoginRestore: Boolean,
  ) {
    val metaJson =
      JSONObject()
        .apply {
          put("email", email)
          put("revision", revision)
          put("studentCount", studentCount)
          put("sessionCount", sessionCount)
          put("activityCount", activityCount)
          put("isAutoLoginRestore", isAutoLoginRestore)
        }
        .toString()
    val quotedPayload = JSONObject.quote(payloadJson)
    runOnUiThread {
      webViewRef?.evaluateJavascript(
        "window.__onCloudBackupRestored && window.__onCloudBackupRestored($quotedPayload, $metaJson);",
        null,
      )
    }
  }

  private fun pushCloudErrorToWebView(title: String, message: String) {
    val quotedTitle = JSONObject.quote(title)
    val quotedMsg = JSONObject.quote(message)
    runOnUiThread {
      webViewRef?.evaluateJavascript(
        "window.__onCloudBackupError && window.__onCloudBackupError($quotedTitle, $quotedMsg);",
        null,
      )
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createConfiguredWebView(context: Context): WebView {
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

      addJavascriptInterface(
        object {
          @JavascriptInterface
          fun getCloudStatusJson(): String = buildCloudStatusJson()

          @JavascriptInterface
          fun signInWithGoogle() {
            lifecycleScope.launch {
              val signInResult = GoogleSignInHelper.signInInteractive(this@MainActivity)
              signInResult.fold(
                onSuccess = {
                  BackupSyncCoordinator.refreshStatus(applicationContext)
                  pushCloudStatusToWebView(shouldSyncOnNewAuth = false)

                  val downloadResult = cloudBackupRepository.downloadLatestBackupForCurrentUser()
                  downloadResult.fold(
                    onSuccess = { downloaded ->
                      if (downloaded != null) {
                        pushCloudRestoreToWebView(
                          payloadJson = downloaded.payloadJson,
                          email = downloaded.email,
                          revision = downloaded.revision,
                          studentCount = downloaded.studentCount,
                          sessionCount = downloaded.sessionCount,
                          activityCount = downloaded.activityCount,
                          isAutoLoginRestore = true,
                        )
                        BackupSyncCoordinator.notifySynced(downloaded.serverUpdatedAtMs)
                      } else {
                        pushCloudStatusToWebView(shouldSyncOnNewAuth = true)
                      }
                    },
                    onFailure = { err ->
                      pushCloudErrorToWebView(
                        "خطا در دریافت بکاپ جیمیل",
                        err.localizedMessage ?: "برقراری ارتباط با فضای ابری ناموفق بود.",
                      )
                      pushCloudStatusToWebView(shouldSyncOnNewAuth = false)
                    },
                  )
                },
                onFailure = { err ->
                  if (err !is GetCredentialCancellationException) {
                    pushCloudErrorToWebView(
                      "خطا در ورود با جیمیل",
                      err.localizedMessage ?: "ورود به حساب گوگل انجام نشد.",
                    )
                  }
                  pushCloudStatusToWebView()
                },
              )
            }
          }

          @JavascriptInterface
          fun signOutGoogle() {
            lifecycleScope.launch {
              BackupSyncCoordinator.cancelPendingWork(applicationContext)
              cloudBackupRepository.clearPendingSnapshot()
              GoogleSignInHelper.signOut(applicationContext)
              BackupSyncCoordinator.refreshStatus(applicationContext)
              pushCloudStatusToWebView()
            }
          }

          @JavascriptInterface
          fun queueBackupSnapshot(
            payloadJson: String,
            studentCount: Int,
            sessionCount: Int,
            activityCount: Int,
            clientUpdatedAtMs: Long,
          ) {
            BackupSyncCoordinator.queueAndTriggerBackup(
              context = applicationContext,
              payloadJson = payloadJson,
              studentCount = studentCount,
              sessionCount = sessionCount,
              activityCount = activityCount,
              clientUpdatedAtMs = clientUpdatedAtMs,
              immediate = false,
            )
          }

          @JavascriptInterface
          fun backupNow(
            payloadJson: String,
            studentCount: Int,
            sessionCount: Int,
            activityCount: Int,
            clientUpdatedAtMs: Long,
          ) {
            if (Firebase.auth.currentUser == null) {
              pushCloudErrorToWebView("نیاز به ورود", "ابتدا با اکانت جیمیل خود وارد شوید.")
              return
            }
            BackupSyncCoordinator.queueAndTriggerBackup(
              context = applicationContext,
              payloadJson = payloadJson,
              studentCount = studentCount,
              sessionCount = sessionCount,
              activityCount = activityCount,
              clientUpdatedAtMs = clientUpdatedAtMs,
              immediate = true,
            )
          }

          @JavascriptInterface
          fun restoreFromCloud() {
            val user = Firebase.auth.currentUser
            if (user == null) {
              pushCloudErrorToWebView("نیاز به ورود", "ابتدا با اکانت جیمیل خود وارد شوید.")
              return
            }
            lifecycleScope.launch {
              val res = cloudBackupRepository.downloadLatestBackupForCurrentUser()
              res.fold(
                onSuccess = { downloaded ->
                  if (downloaded == null) {
                    pushCloudErrorToWebView(
                      "بکاپ یافت نشد",
                      "هنوز بکاپی روی این اکانت جیمیل (${user.email ?: ""}) ذخیره نشده است.",
                    )
                  } else {
                    pushCloudRestoreToWebView(
                      payloadJson = downloaded.payloadJson,
                      email = downloaded.email,
                      revision = downloaded.revision,
                      studentCount = downloaded.studentCount,
                      sessionCount = downloaded.sessionCount,
                      activityCount = downloaded.activityCount,
                      isAutoLoginRestore = false,
                    )
                    BackupSyncCoordinator.notifySynced(downloaded.serverUpdatedAtMs)
                  }
                },
                onFailure = { err ->
                  pushCloudErrorToWebView(
                    "خطا در بازیابی ابری",
                    err.localizedMessage ?: "دریافت بکاپ از جیمیل ناموفق بود.",
                  )
                },
              )
            }
          }
        },
        "AndroidCloudBridge",
      )

      addJavascriptInterface(
        object {
          @JavascriptInterface
          fun generateContentAsync(
            requestId: String,
            modelId: String,
            precisionId: String,
            payloadJsonOrPrompt: String,
          ) {
            lifecycleScope.launch {
              val result =
                try {
                  FirebaseAiService.generateContent(
                    modelId = modelId,
                    precisionId = precisionId,
                    payloadJsonOrPrompt = payloadJsonOrPrompt,
                  )
                } catch (e: CancellationException) {
                  throw e
                } catch (e: Exception) {
                  Result.failure(e)
                }

              val success = result.isSuccess
              val textOrError =
                result.getOrElse { err ->
                  err.localizedMessage ?: "خطا در ارتباط با سرویس هوش مصنوعی جمنای"
                }

              val reqLiteral = JSONObject.quote(requestId)
              val payloadLiteral = JSONObject.quote(textOrError)
              runOnUiThread {
                webViewRef?.evaluateJavascript(
                  "window.__onAndroidAiResponse && window.__onAndroidAiResponse($reqLiteral, $success, $payloadLiteral);",
                  null,
                )
              }
            }
          }
        },
        "AndroidAiBridge",
      )

      webViewClient =
        object : WebViewClient() {
          override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
          ): WebResourceResponse? {
            val url = request?.url ?: return super.shouldInterceptRequest(view, request)
            if (url.host == WebViewSupport.LOCAL_APP_HOST) {
              val assetResponse = WebViewSupport.openLocalAssetResponse(context, url.path)
              if (assetResponse != null) {
                return assetResponse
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
            pushCloudStatusToWebView()
            BackupSyncCoordinator.flushPendingIfConnected(applicationContext)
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
    authListener?.let { Firebase.auth.removeAuthStateListener(it) }
    authListener = null
    if (networkCallbackRegistered) {
      val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
      try {
        cm?.unregisterNetworkCallback(networkCallback)
      } catch (_: Exception) {
      }
      networkCallbackRegistered = false
    }
    webViewRef?.apply {
      stopLoading()
      destroy()
    }
    webViewRef = null
    super.onDestroy()
  }
}
