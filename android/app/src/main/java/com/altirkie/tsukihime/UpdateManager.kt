package com.altirkie.tsukihime

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.ProgressBar
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 应用内更新：双源（NAS 镜像 / GitHub Releases）。
 *
 * NAS 为默认源：走自家 Alist 直连，不受 Cloudflare 跨境路由影响；
 * 用户在对话框里可一键切到 GitHub。清单格式见 CI 生成的 `latest.json`：
 * `{ version, versionCode, url, githubUrl, sha256, size, notes }`。
 */
object UpdateManager {

	private const val TAG = "TsukiUpdate"
	private const val PREFS = "tsukihime_update"
	private const val KEY_SOURCE = "source"
	private const val KEY_LAST_CHECK = "last_check"

	const val SOURCE_NAS = "nas"
	const val SOURCE_GITHUB = "github"

	private const val NAS_MANIFEST = "https://nas.rikbyte.com:8443/d/tsukihime-remaster/latest.json"
	private const val GITHUB_MANIFEST =
		"https://github.com/zhuyikai2002/tsukihime-remake-web-all-ages/releases/latest/download/latest.json"

	/** 两次自动检查之间的最小间隔（毫秒）。 */
	private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000

	private val io = Executors.newSingleThreadExecutor()

	data class Release(
		val version: String,
		val versionCode: Int,
		val url: String,
		val githubUrl: String,
		val sha256: String,
		val notes: String,
	)

	fun source(context: Context): String =
		context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
			.getString(KEY_SOURCE, SOURCE_NAS) ?: SOURCE_NAS

	fun setSource(context: Context, value: String) {
		context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
			.edit().putString(KEY_SOURCE, if (value == SOURCE_GITHUB) SOURCE_GITHUB else SOURCE_NAS)
			.apply()
	}

	fun installedVersion(context: Context): Pair<String, Int> = try {
		val info = context.packageManager.getPackageInfo(context.packageName, 0)
		val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
			info.longVersionCode.toInt()
		} else {
			@Suppress("DEPRECATION")
			info.versionCode
		}
		(info.versionName ?: "0") to code
	} catch (e: Exception) {
		"0" to 0
	}

	/** 启动时调用：距上次成功检查不足 6 小时则跳过，避免每次冷启动都打网络。 */
	fun maybeCheck(activity: Activity) {
		val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
		val now = System.currentTimeMillis()
		if (now - prefs.getLong(KEY_LAST_CHECK, 0L) < CHECK_INTERVAL_MS) return
		check(activity, silent = true)
	}

	private fun markChecked(context: Context) {
		context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
			.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
	}

	/** 手动检查（`silent = false` 时即使已是最新也会给反馈）。 */
	fun check(activity: Activity, silent: Boolean) {
		val src = source(activity)
		io.execute {
			val release = try {
				fetch(activity, src).also { markChecked(activity) }
			} catch (e: Exception) {
				// 失败不记时间，下次启动重试
				Log.w(TAG, "检查更新失败: ${e.message}")
				null
			}
			val (currentName, currentCode) = installedVersion(activity)
			activity.runOnUiThread {
				if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
				when {
					release == null -> if (!silent) {
						AlertDialog.Builder(activity)
							.setTitle(R.string.update_failed)
							.setMessage(activity.getString(R.string.update_failed_hint))
							.setPositiveButton(R.string.update_switch_source) { _, _ -> switchSource(activity) }
							.setNegativeButton(android.R.string.ok, null)
							.show()
					}
					release.versionCode <= currentCode -> if (!silent) {
						AlertDialog.Builder(activity)
							.setTitle(R.string.update_latest)
							.setMessage(activity.getString(R.string.update_current, currentName))
							.setPositiveButton(android.R.string.ok, null)
							.show()
					}
					else -> prompt(activity, release, currentName)
				}
			}
		}
	}

	private fun prompt(activity: Activity, release: Release, currentName: String) {
		val srcLabel = if (source(activity) == SOURCE_GITHUB) {
			activity.getString(R.string.update_source_github)
		} else {
			activity.getString(R.string.update_source_nas)
		}
		AlertDialog.Builder(activity)
			.setTitle(activity.getString(R.string.update_available, release.version))
			.setMessage(
				activity.getString(R.string.update_current, currentName) + "\n" +
					activity.getString(R.string.update_source_label, srcLabel) +
					if (release.notes.isBlank()) "" else "\n\n${release.notes}",
			)
			.setPositiveButton(R.string.update_download) { _, _ -> download(activity, release) }
			.setNeutralButton(R.string.update_switch_source) { _, _ -> switchSource(activity) }
			.setNegativeButton(android.R.string.cancel, null)
			.show()
	}

	private fun switchSource(activity: Activity) {
		val next = if (source(activity) == SOURCE_NAS) SOURCE_GITHUB else SOURCE_NAS
		setSource(activity, next)
		val label = if (next == SOURCE_GITHUB) {
			activity.getString(R.string.update_source_github)
		} else {
			activity.getString(R.string.update_source_nas)
		}
		android.widget.Toast.makeText(activity, activity.getString(R.string.update_source_changed, label), android.widget.Toast.LENGTH_SHORT).show()
		check(activity, silent = false)
	}

	private fun download(activity: Activity, release: Release) {
		val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
			max = 100
			setPadding(48, 32, 48, 32)
		}
		val dialog = AlertDialog.Builder(activity)
			.setTitle(R.string.update_downloading)
			.setView(bar)
			.setCancelable(false)
			.create()
		dialog.show()

		val url = if (source(activity) == SOURCE_GITHUB && release.githubUrl.isNotBlank()) {
			release.githubUrl
		} else {
			release.url
		}

		io.execute {
			try {
				val file = downloadTo(activity, url) { pct ->
					activity.runOnUiThread { bar.progress = pct }
				}
				if (release.sha256.isNotBlank() && !sha256(file).equals(release.sha256, ignoreCase = true)) {
					throw IllegalStateException("校验失败")
				}
				activity.runOnUiThread {
					dialog.dismiss()
					if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
					install(activity, file)
				}
			} catch (e: Exception) {
				Log.w(TAG, "下载失败: ${e.message}")
				activity.runOnUiThread {
					dialog.dismiss()
					if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
					AlertDialog.Builder(activity)
						.setTitle(R.string.update_failed)
						.setMessage(e.message ?: "")
						.setPositiveButton(android.R.string.ok, null)
						.show()
				}
			}
		}
	}

	private fun fetch(context: Context, source: String): Release {
		val manifest = if (source == SOURCE_GITHUB) GITHUB_MANIFEST else NAS_MANIFEST
		val raw = httpGet(manifest)
		val obj = JSONObject(raw)
		return Release(
			version = obj.optString("version"),
			versionCode = obj.optInt("versionCode", 0),
			url = obj.optString("url"),
			githubUrl = obj.optString("githubUrl"),
			sha256 = obj.optString("sha256"),
			notes = obj.optString("notes"),
		)
	}

	private fun httpGet(url: String): String {
		val conn = (URL(url).openConnection() as HttpURLConnection).apply {
			connectTimeout = 15_000
			readTimeout = 20_000
			instanceFollowRedirects = true
			setRequestProperty("Accept", "application/json")
		}
		try {
			if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
			return conn.inputStream.bufferedReader().use { it.readText() }
		} finally {
			conn.disconnect()
		}
	}

	private fun downloadTo(context: Context, url: String, onProgress: (Int) -> Unit): File {
		val target = File(context.cacheDir, "tsukihime-update.apk")
		val conn = (URL(url).openConnection() as HttpURLConnection).apply {
			connectTimeout = 15_000
			readTimeout = 60_000
			instanceFollowRedirects = true
		}
		try {
			if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
			val total = conn.contentLengthLong
			conn.inputStream.use { input ->
				target.outputStream().use { output ->
					val buf = ByteArray(256 * 1024)
					var written = 0L
					var last = -1
					while (true) {
						val n = input.read(buf)
						if (n < 0) break
						output.write(buf, 0, n)
						written += n
						if (total > 0) {
							val pct = (written * 100 / total).toInt()
							if (pct != last) {
								last = pct
								onProgress(pct)
							}
						}
					}
				}
			}
			return target
		} finally {
			conn.disconnect()
		}
	}

	private fun sha256(file: File): String {
		val digest = MessageDigest.getInstance("SHA-256")
		file.inputStream().use { input ->
			val buf = ByteArray(256 * 1024)
			while (true) {
				val n = input.read(buf)
				if (n < 0) break
				digest.update(buf, 0, n)
			}
		}
		return digest.digest().joinToString("") { "%02x".format(it) }
	}

	private fun install(activity: Activity, file: File) {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
			!activity.packageManager.canRequestPackageInstalls()
		) {
			android.widget.Toast.makeText(activity, R.string.update_need_permission, android.widget.Toast.LENGTH_LONG).show()
			runCatching {
				activity.startActivity(
					Intent(
						Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
						Uri.parse("package:${activity.packageName}"),
					),
				)
			}
			return
		}
		val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
		val intent = Intent(Intent.ACTION_VIEW).apply {
			setDataAndType(uri, "application/vnd.android.package-archive")
			addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
		}
		activity.startActivity(intent)
	}
}
