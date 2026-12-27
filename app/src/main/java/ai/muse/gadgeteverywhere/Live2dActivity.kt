package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.ref.WeakReference

/**
 * Fullscreen immersive WebView display for `screen.live2d`.
 * Implements [MuseScreen] so `screen.clear` and service shutdown close it cleanly,
 * without interfering with voice input, wake word, or native media playback.
 */
class Live2dActivity : Activity(), MuseScreen {
    private var webView: WebView? = null
    private lateinit var workspaceRoot: File
    @Volatile private var activeTarget: Live2dPolicy.Target? = null
    private var job = ""
    private var titleText = ""
    private var pageState = "loading"
    private var errorReason: String? = null
    private var mainFrameFailed = false
    private var shownEmitted = false

    override fun closeMuseScreen() = finish()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.decorView.setBackgroundColor(Color.BLACK)
        workspaceRoot = File(filesDir, "workspace").apply { mkdirs() }.canonicalFile

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val view = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        configureWebView(view)
        webView = view
        root.addView(view)
        setContentView(root)
        hideBars()
        render(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render(intent)
    }

    override fun onResume() {
        super.onResume()
        hideBars()
        webView?.onResume()
        val bridge = DeviceBridge.current
        if (bridge != null && activeTarget != null && !isFinishing && !isDestroyed) {
            val current = bridge.museScreen.get()
            if (current == null || current === this) {
                bridge.museScreen = WeakReference(this)
                bridge.screen = statusJson()
            }
        }
    }

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finish()
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            finish()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        activeTarget = null
        destroyWebView()
        DeviceBridge.current?.let {
            if (it.museScreen.get() === this) {
                it.museScreen.clear()
                it.screen = JSONObject().put("state", "hidden").put("job_id", job)
            }
        }
        super.onDestroy()
    }

    private fun render(intent: Intent) {
        val bridge = DeviceBridge.current ?: return finish()
        val request = try {
            JSONObject(intent.getStringExtra("request") ?: "{}")
        } catch (_: Exception) {
            return finish()
        }
        val url = if (!request.isNull("url")) request.optString("url") else null
        val path = if (!request.isNull("path")) request.optString("path") else null
        val requestedTitle = if (!request.isNull("title")) request.optString("title", "") else ""
        val resolved = try {
            Live2dPolicy.resolveTarget(
                url = url,
                path = path,
                title = requestedTitle,
                workspaceRoot = workspaceRoot,
            )
        } catch (_: IllegalArgumentException) {
            job = request.optString("job_id")
            pageState = "error"
            errorReason = "invalid_target"
            if (bridge.museScreen.get() === this) bridge.museScreen.clear()
            bridge.screen = statusJson()
            bridge.emit("screen.error", JSONObject().put("job_id", job).put("mode", "live2d").put("error", "invalid_target"))
            return finish()
        }

        job = request.optString("job_id")
        titleText = resolved.title
        pageState = "loading"
        errorReason = null
        mainFrameFailed = false
        shownEmitted = false
        activeTarget = resolved

        setTitle(titleText.ifBlank { getString(R.string.app_name) })
        bridge.museScreen = WeakReference(this)
        bridge.screen = statusJson()

        val view = webView ?: return finish()
        applyTargetSettings(view, resolved)
        view.stopLoading()
        view.loadUrl(resolved.loadUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        view.webViewClient = if (Build.VERSION.SDK_INT >= 26) Api26Live2dWebViewClient() else Live2dWebViewClient()
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                request.deny()
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback,
            ) {
                callback.invoke(origin, false, false)
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?,
            ): Boolean {
                result?.cancel()
                return true
            }
        }
    }

    private fun applyTargetSettings(view: WebView, target: Live2dPolicy.Target) {
        val isFile = target is Live2dPolicy.Target.WorkspaceFile
        view.settings.apply {
            allowFileAccess = isFile
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = isFile
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
        }
    }

    private open inner class Live2dWebViewClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val target = activeTarget ?: return true
            val requestUrl = request.url?.toString()
            return !Live2dPolicy.isAllowedNavigation(requestUrl, target)
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val target = activeTarget ?: return forbiddenResponse()
            val requestUrl = request.url?.toString()
            return if (Live2dPolicy.isAllowedResource(requestUrl, request.isForMainFrame, target)) {
                null
            } else {
                forbiddenResponse()
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (mainFrameFailed || isFinishing || isDestroyed) return
            pageState = "rendered"
            errorReason = null
            DeviceBridge.current?.let { bridge ->
                if (bridge.museScreen.get() === this@Live2dActivity) {
                    bridge.screen = statusJson()
                }
                if (!shownEmitted) {
                    shownEmitted = true
                    bridge.emit("screen.shown", JSONObject().put("job_id", job).put("mode", "live2d"))
                }
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame || isFinishing || isDestroyed) return
            recordMainFrameError("load_error_${error.errorCode}")
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (!request.isForMainFrame || errorResponse.statusCode < 400 || isFinishing || isDestroyed) return
            recordMainFrameError("http_${errorResponse.statusCode}")
        }
    }

    @RequiresApi(26)
    private inner class Api26Live2dWebViewClient : Live2dWebViewClient() {
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            recordMainFrameError("renderer_gone")
            DeviceBridge.current?.let { if (it.museScreen.get() === this@Live2dActivity) it.museScreen.clear() }
            destroyWebView()
            finish()
            return true
        }
    }

    private fun recordMainFrameError(reason: String) {
        mainFrameFailed = true
        pageState = "error"
        errorReason = reason
        DeviceBridge.current?.let { bridge ->
            if (bridge.museScreen.get() === this) {
                bridge.screen = statusJson()
            }
            bridge.emit("screen.error", JSONObject().put("job_id", job).put("mode", "live2d").put("error", reason))
        }
    }

    private fun forbiddenResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "utf-8",
            403,
            "Forbidden",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )

    private fun statusJson(): JSONObject = JSONObject()
        .put(
            "state",
            when (pageState) {
                "rendered" -> "rendered"
                "error" -> "error"
                else -> "loading"
            },
        )
        .put("mode", "live2d")
        .put("job_id", job)
        .put("title", titleText)
        .put("source", activeTarget?.sourceKind ?: "")
        .put("page_state", pageState)
        .apply { errorReason?.let { put("error", it) } }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    private fun destroyWebView() {
        val view = webView ?: return
        webView = null
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.webViewClient = WebViewClient()
        view.webChromeClient = null
        view.destroy()
    }
}
