package com.altirkie.tsukihime

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.ProgressBar
import androidx.core.app.NotificationCompat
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
 * 关键设计：
 * - 安装包落在 `filesDir/updates/`（不是 cacheDir），避免系统清缓存后"找不到安装包"。
 * - 下载走 HTTP Range 续传，中断后从头再来不会白费已下载的 1.4 GB 中的任何一段。
 * - 待安装状态持久化在 SharedPreferences：授权"安装未知应用"后回到应用，
 *   [resumePendingInstall] 自动继续安装，无需重新下载。
 * - 下载进度推前台通知，切到别的应用也能看到。
 */
object UpdateManager {

	private const val TAG = "TsukiUpdate"
	private const val PREFS = "tsukihime_update"
	private const val KEY_SOURCE = "source"
	private const val KEY_LAST_CHECK = "last_check"
	private const val KEY_PENDING_FILE = "pending_file"
	private const val KEY_PENDING_CODE = "pending_code"
	private const val KEY_LAST_LAUNCH = "last_launch"

	private const val CHANNEL_ID = "update_download"
	private const val NOTIFY_PROGRESS = 0x7a11
	private const val NOTIFY_DONE = 0x7a12

	const val SOURCE_NAS = "nas"
	const val SOURCE_GITHUB = "github"

	private const val NAS_MANIFEST =
		"https://nas.rikbyte.com:8443/d/tsukihime-remaster/latest.json"
	private const val GITHUB_MANIFEST =
		"https://github.com/zhuyikai2002/tsukihime-remake-web-all-ages/releases/latest/download/latest.json"

	/** 两次自动检查之间的最小间隔（毫秒）。 */
	private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
	/** 同一待安装包的最短重复拉起间隔，防止 onResume 反复弹安装器。 */
	private const val LAUNCH_THROTTLE_MS = 10_000L

	private val io = Executors.newSingleThreadExecutor()

	data class Release(
		val version: String,
		val versionCode: Int,
		val url: String,
		val githubUrl: String,
		val sha256: String,
		val notes: String,
	)

	private fun prefs(context: Context) =
		context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

	fun source(context: Context): String =
		prefs(context).getString(KEY_SOURCE, SOURCE_NAS) ?: SOURCE_NAS

	fun setSource(context: Context, value: String) {
		prefs(context).edit()
			.putString(KEY_SOURCE, if (value == SOURCE_GITHUB) SOURCE_GITHUB else SOURCE_NAS)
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

	// ---------------------------------------------------------------- 待安装状态

	private fun pendingFile(context: Context): File? {
		val path = prefs(context).getString(KEY_PENDING_FILE, null) ?: return null
		val f = File(path)
		return if (f.isFile && f.length() > 0) f else null
	}

	/** 是否有已下载待安装的包（供界面按钮判断）。 */
	fun hasPendingInstall(context: Context): Boolean = pendingFile(context) != null

	private fun setPending(context: Context, file: File, versionCode: Int) {
		prefs(context).edit()
			.putString(KEY_PENDING_FILE, file.absolutePath)
			.putInt(KEY_PENDING_CODE, versionCode)
			.apply()
	}

	private fun clearPending(context: Context) {
		val path = prefs(context).getString(KEY_PENDING_FILE, null)
		prefs(context).edit()
			.remove(KEY_PENDING_FILE)
			.remove(KEY_PENDING_CODE)
			.remove(KEY_LAST_LAUNCH)
			.apply()
		// 只删我们自己下载的那一个文件
		if (path != null) {
			runCatching { File(path).takeIf { it.parentFile?.name == "updates" }?.delete() }
		}
	}

	// ---------------------------------------------------------------- 检查

	/** 启动时调用：距上次成功检查不足 6 小时则跳过，避免每次冷启动都打网络。 */
	fun maybeCheck(activity: Activity) {
		val now = System.currentTimeMillis()
		if (now - prefs(activity).getLong(KEY_LAST_CHECK, 0L) < CHECK_INTERVAL_MS) return
		check(activity, silent = true)
	}

	/** 手动检查（`silent = false` 时即使已是最新也会给反馈）。 */
	fun check(activity: Activity, silent: Boolean) {
		val src = source(activity)
		io.execute {
			val release = try {
				fetch(src).also {
					prefs(activity).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
				}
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
							.setMessage(R.string.update_failed_hint)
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
		toast(activity, activity.getString(R.string.update_source_changed, label))
		check(activity, silent = false)
	}

	// ---------------------------------------------------------------- 下载

	private fun downloadDir(context: Context) = File(context.filesDir, "updates").apply { mkdirs() }

	private fun download(activity: Activity, release: Release) {
		val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
			max = 100
			setPadding(48, 32, 48, 32)
		}
		val dialog = AlertDialog.Builder(activity)
			.setTitle(R.string.update_downloading)
			.setView(bar)
			.setCancelable(true)
			.setNegativeButton(R.string.update_background) { _, _ ->
				toast(activity, activity.getString(R.string.update_in_background))
			}
			.create()
		dialog.show()

		val url = if (source(activity) == SOURCE_GITHUB && release.githubUrl.isNotBlank()) {
			release.githubUrl
		} else {
			release.url
		}

		io.execute {
			try {
				val file = downloadTo(activity, url, release.versionCode) { pct ->
					activity.runOnUiThread { runCatching { bar.progress = pct } }
				}
				if (release.sha256.isNotBlank() && !sha256(file).equals(release.sha256, ignoreCase = true)) {
					file.delete()
					throw IllegalStateException(activity.getString(R.string.update_checksum_failed))
				}
				setPending(activity, file, release.versionCode)
				notifyDone(activity, release.version)
				activity.runOnUiThread {
					runCatching { dialog.dismiss() }
					if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
					install(activity, announce = false)
				}
			} catch (e: Exception) {
				Log.w(TAG, "下载失败: ${e.message}")
				cancelNotification(activity)
				activity.runOnUiThread {
					runCatching { dialog.dismiss() }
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

	/**
	 * 下载并写入 `filesDir/updates/`。已存在的部分文件用 HTTP Range 续传；
	 * 服务器不支持 Range（返回 200）时从头写，不会产生拼接损坏的文件。
	 *
	 * `versionCode` 参与文件名，升级后旧包不会与新包互相覆盖。
	 */
	private fun downloadTo(
		context: Context,
		url: String,
		versionCode: Int,
		onProgress: (Int) -> Unit,
	): File {
		val target = File(downloadDir(context), "tsukihime-$versionCode.apk")
		val have = if (target.isFile) target.length() else 0L

		val conn = (URL(url).openConnection() as HttpURLConnection).apply {
			connectTimeout = 15_000
			readTimeout = 60_000
			instanceFollowRedirects = true
			if (have > 0) setRequestProperty("Range", "bytes=$have-")
		}
		try {
			val code = conn.responseCode
			if (code !in 200..299) error("HTTP $code")
			val resumed = code == 206 && have > 0
			val total = (if (resumed) have else 0L) + conn.contentLengthLong.coerceAtLeast(0)
			var written = if (resumed) have else 0L
			var last = -1
			conn.inputStream.use { input ->
				// 续传必须 append 方式打开；非续传则截断重写。
				// 注意不能先调 target.outputStream() 再判断——那会先把文件清空。
				val out = java.io.FileOutputStream(target, resumed)
				out.use { o ->
					val buf = ByteArray(256 * 1024)
					while (true) {
						val n = input.read(buf)
						if (n < 0) break
						o.write(buf, 0, n)
						written += n
						if (total > 0) {
							val pct = (written * 100 / total).toInt()
							if (pct != last) {
								last = pct
								onProgress(pct)
								notifyProgress(context, pct)
							}
						}
					}
				}
			}
			onProgress(100)
			return target
		} finally {
			conn.disconnect()
		}
	}

	// ---------------------------------------------------------------- 通知

	private fun ensureChannel(context: Context) {
		val nm = context.getSystemService(NotificationManager::class.java) ?: return
		if (nm.getNotificationChannel(CHANNEL_ID) != null) return
		nm.createNotificationChannel(
			NotificationChannel(
				CHANNEL_ID,
				context.getString(R.string.update_channel_name),
				NotificationManager.IMPORTANCE_LOW,
			).apply {
				description = context.getString(R.string.update_channel_desc)
				setShowBadge(false)
			},
		)
	}

	private fun notifyProgress(context: Context, pct: Int) {
		val nm = context.getSystemService(NotificationManager::class.java) ?: return
		ensureChannel(context)
		val n = NotificationCompat.Builder(context, CHANNEL_ID)
			.setSmallIcon(android.R.drawable.stat_sys_download)
			.setContentTitle(context.getString(R.string.update_downloading))
			.setContentText("$pct%")
			.setProgress(100, pct, false)
			.setOngoing(true)
			.setOnlyAlertOnce(true)
			.setPriority(NotificationCompat.PRIORITY_LOW)
			.build()
		runCatching { nm.notify(NOTIFY_PROGRESS, n) }
	}

	private fun notifyDone(context: Context, version: String) {
		val nm = context.getSystemService(NotificationManager::class.java) ?: return
		ensureChannel(context)
		val open = PendingIntent.getActivity(
			context,
			0,
			Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
			PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
		)
		val n = NotificationCompat.Builder(context, CHANNEL_ID)
			.setSmallIcon(android.R.drawable.stat_sys_download_done)
			.setContentTitle(context.getString(R.string.update_ready, version))
			.setContentText(context.getString(R.string.update_ready_hint))
			.setAutoCancel(true)
			.setContentIntent(open)
			.setPriority(NotificationCompat.PRIORITY_LOW)
			.build()
		runCatching {
			nm.cancel(NOTIFY_PROGRESS)
			nm.notify(NOTIFY_DONE, n)
		}
	}

	private fun cancelNotification(context: Context) {
		context.getSystemService(NotificationManager::class.java)
			?.let { runCatching { it.cancel(NOTIFY_PROGRESS) } }
	}

	// ---------------------------------------------------------------- 安装

	/** 用户从设置页授权后回到应用时调用：自动续上被中断的安装。 */
	fun resumePendingInstall(activity: Activity) {
		val ctx = activity.applicationContext
		val (_, current) = installedVersion(activity)
		val pendingCode = prefs(activity).getInt(KEY_PENDING_CODE, 0)
		// 新版本已经装上（versionCode 抬升），清理旧包与状态
		if (pendingCode > 0 && current >= pendingCode) {
			clearPending(activity)
			cancelNotification(activity)
			return
		}
		val file = pendingFile(activity) ?: return
		if (!canInstall(activity)) return

		val last = prefs(activity).getLong(KEY_LAST_LAUNCH, 0L)
		val now = SystemClock.elapsedRealtime()
		if (now - last < LAUNCH_THROTTLE_MS) return
		prefs(activity).edit().putLong(KEY_LAST_LAUNCH, now).apply()

		Log.i(TAG, "续装待安装包: ${file.name}")
		launchInstaller(activity, file)
	}

	/**
	 * 安装已下载的包。缺「安装未知应用」权限时引导授权；
	 * 因为待安装状态已持久化，用户授权返回后 [resumePendingInstall] 会自动继续。
	 */
	fun install(activity: Activity, announce: Boolean = true) {
		val file = pendingFile(activity)
		if (file == null) {
			if (announce) toast(activity, activity.getString(R.string.update_no_package))
			return
		}
		if (!canInstall(activity)) {
			toast(activity, activity.getString(R.string.update_need_permission))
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
		prefs(activity).edit().putLong(KEY_LAST_LAUNCH, SystemClock.elapsedRealtime()).apply()
		launchInstaller(activity, file)
	}

	private fun canInstall(context: Context): Boolean =
		Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
			context.packageManager.canRequestPackageInstalls()

	private fun launchInstaller(activity: Activity, file: File) {
		val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
		val intent = Intent(Intent.ACTION_VIEW).apply {
			setDataAndType(uri, "application/vnd.android.package-archive")
			addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
		}
		runCatching { activity.startActivity(intent) }
			.onFailure {
				Log.w(TAG, "拉起安装器失败: ${it.message}")
				toast(activity, activity.getString(R.string.update_no_package))
			}
	}

	// ---------------------------------------------------------------- 工具

	private fun fetch(source: String): Release {
		val manifest = if (source == SOURCE_GITHUB) GITHUB_MANIFEST else NAS_MANIFEST
		val obj = JSONObject(httpGet(manifest))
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

	private fun toast(activity: Activity, msg: String) {
		runCatching {
			android.widget.Toast.makeText(activity, msg, android.widget.Toast.LENGTH_SHORT).show()
		}
	}
}
