package com.altirkie.tsukihime

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

class MainActivity : Activity() {

	private lateinit var webView: WebView
	private var server: LocalServer? = null
	private var port = LocalServer.BASE_PORT

	@SuppressLint("SetJavaScriptEnabled")
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		window.statusBarColor = Color.BLACK
		window.navigationBarColor = Color.BLACK
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
			window.attributes.layoutInDisplayCutoutMode =
				WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
		}

		server = LocalServer(applicationContext).also { port = it.start() }

		webView = WebView(this).apply {
			layoutParams = ViewGroup.LayoutParams(
				ViewGroup.LayoutParams.MATCH_PARENT,
				ViewGroup.LayoutParams.MATCH_PARENT,
			)
			setBackgroundColor(Color.BLACK)
			settings.apply {
				javaScriptEnabled = true
				domStorageEnabled = true
				databaseEnabled = true
				mediaPlaybackRequiresUserGesture = false
				allowFileAccess = false
				allowContentAccess = false
				cacheMode = WebSettings.LOAD_DEFAULT
				useWideViewPort = true
				loadWithOverviewMode = true
				setSupportZoom(false)
				builtInZoomControls = false
				displayZoomControls = false
				textZoom = 100
				mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
				userAgentString = "$userAgentString TsukihimeRemaster/1.9.10"
			}
			webViewClient = object : WebViewClient() {
				override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
					val url = request.url
					if (url.host == "127.0.0.1" && url.port == port) return false
					runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
					return true
				}
			}
		}
		setContentView(webView)
		// 必须在 setContentView 之后：window.insetsController 依赖已创建的 DecorView
		hideSystemBars()
		webView.loadUrl("http://127.0.0.1:$port/")

		// 延后检查更新：先让游戏把贴图/语音加载完，避免抢带宽
		webView.postDelayed({ runCatching { UpdateManager.maybeCheck(this) } }, 20_000)
	}

	override fun onWindowFocusChanged(hasFocus: Boolean) {
		super.onWindowFocusChanged(hasFocus)
		if (hasFocus) hideSystemBars()
	}

	private fun hideSystemBars() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			window.setDecorFitsSystemWindows(false)
			runCatching {
				window.insetsController?.let { controller ->
					controller.hide(WindowInsets.Type.systemBars())
					controller.systemBarsBehavior =
						WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
				}
			}
		} else {
			@Suppress("DEPRECATION")
			window.decorView.systemUiVisibility = (
				View.SYSTEM_UI_FLAG_FULLSCREEN or
					View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
					View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
					View.SYSTEM_UI_FLAG_LAYOUT_STABLE
				)
		}
	}

	@Deprecated("Deprecated in Java")
	override fun onBackPressed() {
		AlertDialog.Builder(this)
			.setTitle(R.string.exit_title)
			.setMessage(R.string.exit_message)
			.setNegativeButton(R.string.exit_cancel, null)
			.setPositiveButton(R.string.exit_confirm) { _, _ ->
				runCatching { super.onBackPressed() }
				finish()
			}
			.show()
	}

	override fun onDestroy() {
		runCatching { server?.stop() }
		server = null
		webView.apply {
			loadUrl("about:blank")
			stopLoading()
			destroy()
		}
		super.onDestroy()
	}
}
