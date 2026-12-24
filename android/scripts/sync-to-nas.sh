#!/usr/bin/env bash
# 把构建产物同步到 NAS（Alist 的 Local 存储根：/Volumes/Untitled/nas）。
#
# 目录约定与 recording-timer 一致：NAS 根下按项目名建目录，
# 目录内放发行文件 + 校验和 + 构建说明。
#
# 用法：
#   bash android/scripts/sync-to-nas.sh [APK路径]
#   APK 默认取 android/app/build/outputs/apk/release/app-release.apk
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
NAS_ROOT="${NAS_ROOT:-/Volumes/Untitled/nas}"
REMOTE_DIR="${NAS_ROOT}/tsukihime-remaster"

APK="${1:-${ANDROID_DIR}/app/build/outputs/apk/release/app-release.apk}"
VERSION="$(grep -oE 'versionName = "[^"]+"' "${ANDROID_DIR}/app/build.gradle.kts" | head -1 | sed -E 's/.*"([^"]+)"/\1/')"
VERSION="${TSUKI_VERSION:-$VERSION}"
APK_NAME="TsukihimeRemaster-${VERSION}-android.apk"

if [[ ! -f "$APK" ]]; then
	echo "✖ 找不到 APK：$APK（先执行 cd android && ./gradlew assembleRelease）" >&2
	exit 1
fi

if [[ ! -d "$NAS_ROOT" ]]; then
	echo "✖ NAS 未挂载：$NAS_ROOT 不存在。" >&2
	echo "  请先接上外置盘（APFS「Untitled」），确认 mount | grep Untitled 有输出后重试。" >&2
	exit 1
fi

mkdir -p "$REMOTE_DIR"

sha="$(shasum -a 256 "$APK" | cut -d' ' -f1)"
size="$(du -h "$APK" | cut -f1)"

echo "→ 复制 APK（${size}）到 ${REMOTE_DIR}/${APK_NAME}"
cp -f "$APK" "${REMOTE_DIR}/${APK_NAME}"

cat > "${REMOTE_DIR}/BUILD.md" <<EOF
# 月姬 · 重制版 · Android 自打包版 ${VERSION}

| 项 | 值 |
| --- | --- |
| 版本 | ${VERSION}（versionCode $(grep -oE 'versionCode = [0-9]+' "${ANDROID_DIR}/app/build.gradle.kts" | head -1 | grep -oE '[0-9]+')） |
| 文件 | \`${APK_NAME}\` |
| 体积 | ${size} |
| SHA-256 | \`${sha}\` |
| 包名 | \`com.altirkie.tsukihime.remaster\` |
| 最低系统 | Android 8.0（API 26） |
| 构建时间 | $(date '+%Y-%m-%d %H:%M:%S %z') |
| 构建主机 | $(hostname -s) |

## 来源

- 上游：[heruixii/tsukihime-remake-web-all-ages](https://github.com/heruixii/tsukihime-remake-web-all-ages) v${VERSION}
- 资源：上游 Release 的 \`Tsukihime-Remaster-AllAges-v${VERSION}-Portable.zip\`（1.3 GB）
- 本仓库：Android 工程 \`android/\` + 前端源码

## 构建步骤

\`\`\`bash
npm ci && npm run build
TSUKI_PORTABLE_DIR=/path/to/Portable解压目录 node android/scripts/prepare-assets.mjs
cd android && ./gradlew assembleRelease -PversionName=${VERSION} -PversionCode=10910
bash android/scripts/sync-to-nas.sh
\`\`\`

## 安装

\`\`\`bash
adb install -r ${APK_NAME}
\`\`\`

或允许「安装未知来源应用」后直接安装。需要约 1.5 GB 可用空间。

## 运行时说明

- 1.3 GB 画面/语音全部内置于 APK，安装后完全离线，无外部网络请求。
- 内置 HTTP 服务器监听 \`127.0.0.1:18888\`，WebView 以该 origin 加载游戏。
- 存档位置：App 私有目录 \`files/saves/tsukihime_autosave.thfull\`（含 \`.bak\` 自愈备份），
  与 localStorage / IndexedDB 构成三层防丢；游戏内可导出 \`.thfull\` 跨设备迁移。
- 本构建使用 debug 签名，仅供个人侧载；卸载 App 会删除私有目录中的存档。

## 版权

原作与资源版权归 TYPE-MOON 所有；本项目为免费非营利同人重制，严禁商用与倒卖。
EOF

echo "$sha  ${APK_NAME}" > "${REMOTE_DIR}/SHA256SUMS"

echo "✔ 已同步："
ls -lh "$REMOTE_DIR"
