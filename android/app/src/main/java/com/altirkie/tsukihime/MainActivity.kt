package com.altirkie.tsukihime

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

class MainActivity : Activity() {

	private lateinit var webView: WebView
	private lateinit var updateButton: TextView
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
		val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
		root.addView(webView)
		updateButton = createUpdateButton()
		root.addView(updateButton)
		setContentView(root)
		// 必须在 setContentView 之后：window.insetsController 依赖已创建的 DecorView
		hideSystemBars()
		webView.loadUrl("http://127.0.0.1:$port/")

		requestNotificationPermission()
		refreshUpdateButton()

		// 延后检查更新：先让游戏把贴图/语音加载完，避免抢带宽
		webView.postDelayed({ runCatching { UpdateManager.maybeCheck(this) } }, 20_000)
	}

	override fun onResume() {
		super.onResume()
		// 从「安装未知应用」设置页返回时，续上刚才被中断的安装
		runCatching { UpdateManager.resumePendingInstall(this) }
		refreshUpdateButton()
	}

	/**
	 * 右上角的更新入口。默认低透明度避免干扰游戏画面，触摸时恢复。
	 * 有已下载的包时图标变成安装提示，点击直接续装。
	 */
	private fun createUpdateButton(): TextView {
		val size = (44 * resources.displayMetrics.density).toInt()
		val margin = (16 * resources.displayMetrics.density).toInt()
		return TextView(this).apply {
			gravity = Gravity.CENTER
			setTextColor(Color.WHITE)
			textSize = 20f
			alpha = 0.35f
			background = GradientDrawable().apply {
				shape = GradientDrawable.OVAL
				setColor(Color.argb(110, 0, 0, 0))
				setStroke(2, Color.argb(140, 255, 255, 255))
			}
			layoutParams = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END).apply {
				topMargin = margin
				rightMargin = margin
			}
			setOnClickListener {
				alpha = 0.35f
				showUpdateMenu()
			}
			setOnLongClickListener {
				alpha = 0.35f
				toggleUpdateSource()
				true
			}
		}
	}

	private fun refreshUpdateButton() {
		updateButton.text = if (UpdateManager.hasPendingInstall(this)) "⤓" else "⟳"
	}

	private fun toast(msg: String) {
		runCatching {
			android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
		}
	}

	private fun showUpdateMenu() {
		if (UpdateManager.hasPendingInstall(this)) {
			AlertDialog.Builder(this)
				.setTitle(R.string.update_install_prompt)
				.setPositiveButton(R.string.update_download) { _, _ ->
					UpdateManager.install(this)
				}
				.setNeutralButton(R.string.update_check) { _, _ ->
					UpdateManager.check(this, silent = false)
				}
				.setNegativeButton(android.R.string.cancel, null)
				.show()
			return
		}
		UpdateManager.check(this, silent = false)
	}

	private fun toggleUpdateSource() {
		val next = if (UpdateManager.source(this) == UpdateManager.SOURCE_NAS) {
			UpdateManager.SOURCE_GITHUB
		} else {
			UpdateManager.SOURCE_NAS
		}
		UpdateManager.setSource(this, next)
		val label = getString(
			if (next == UpdateManager.SOURCE_GITHUB) {
				R.string.update_source_github
			} else {
				R.string.update_source_nas
			},
		)
		toast(getString(R.string.update_source_changed, label))
	}

	/** 通知栏进度需要 API 33+ 的运行时权限；拒绝则静默降级为对话框进度。 */
	private fun requestNotificationPermission() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
		if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
		runCatching { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 41) }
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
			.setNeutralButton(R.string.update_check) { _, _ ->
				UpdateManager.check(this, silent = false)
			}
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
