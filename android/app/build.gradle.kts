plugins {
	id("com.android.application")
	id("org.jetbrains.kotlin.android")
}

// 游戏资源目录：android/game 由 android/scripts/prepare-assets.mjs 组装
val gameAssetsDir = rootProject.file("game")

android {
	namespace = "com.altirkie.tsukihime"
	compileSdk = 36

	defaultConfig {
		applicationId = "com.altirkie.tsukihime.remaster"
		minSdk = 26
		targetSdk = 36
		// CI 用 -PversionName / -PversionCode 注入上游 tag 对应的版本
		versionCode = (findProperty("versionCode") as String?)?.toIntOrNull() ?: 10910
		versionName = (findProperty("versionName") as String?) ?: "1.9.10"
	}

	// 媒体资源必须保持未压缩，才能在 APK 内用 AssetFileDescriptor 做 0 拷贝 Range 读取
	androidResources {
		// html/js/css 也必须列为未压缩：只有未压缩条目才能通过 AssetFileDescriptor
		// 拿到 APK 内偏移，从而实现零拷贝 Range 与 ETag 缓存。
		noCompress += listOf(
			"html", "js", "mjs", "css",
			"webp", "png", "jpg", "jpeg", "avif", "svg", "ico",
			"ogg", "opus", "m4a", "mp3", "wav", "flac", "webm",
			"wasm", "woff2", "json", "txt", "map",
		)
	}

	sourceSets.getByName("main") {
		assets.srcDirs("src/main/assets", gameAssetsDir)
	}

	buildTypes {
		release {
			isMinifyEnabled = false
			isShrinkResources = false
			// 侧载发行：使用 debug 签名即可安装；如需正式签名，提供 keystore.properties 后切换。
			signingConfig = signingConfigs.getByName("debug")
		}
	}

	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_21
		targetCompatibility = JavaVersion.VERSION_21
	}

	packaging {
		jniLibs {
			useLegacyPackaging = false
		}
	}
}

kotlin {
	jvmToolchain(21)
}

dependencies {
	// FileProvider：API 24+ 安装 APK 必须用 content:// URI
	implementation("androidx.core:core-ktx:1.13.1")
}

tasks.register("checkGameAssets") {
	doFirst {
		val index = File(gameAssetsDir, "index.html")
		if (!index.isFile) {
			throw GradleException(
				"找不到游戏资源：${gameAssetsDir.path}\n" +
					"请先执行 `npm run build`，再执行 `node android/scripts/prepare-assets.mjs`（需设置 TSUKI_PORTABLE_DIR 指向整合包解压目录）。",
			)
		}
	}
}

tasks.named("preBuild") { dependsOn("checkGameAssets") }
