# 月姬 · 重制版 · Android 自打包版

2021 风格重制美术 × 2000 原版五线剧本 × 全日文语音的《月姬》全年龄同人重制版，**打包成单文件 Android APK**。
1.3 GB 高清画面、配乐与 9,504 条语音全部内置在 APK 内，安装后完全离线运行，无任何外部网络请求。

- **上游项目**：[heruixii/tsukihime-remake-web-all-ages](https://github.com/heruixii/tsukihime-remake-web-all-ages)（fork 来源）
- **开源引擎**：[tsukiweb-public](https://github.com/requinDr/tsukiweb-public)（MIT License）
- **本仓库改动**：仅新增 Android 打包工程（`android/`）与本说明；前端源码、剧本与资源版本与上游 v1.9.10 一致。

> 本仓库是**个人自用打包**，不提供在线游玩，也不分发游戏资源本体：APK 构建所需的 1.3 GB 媒体文件需从上游 Releases 自行下载。

---

## 实现方式

上游是「静态前端 + 本机 HTTP 服务器（Python / PowerShell）+ 浏览器」的离线方案。
Android 无法运行 Python 启动器，也不允许 WebView 以 `file://` 加载（`fetch`、WASM、Web Worker 与存储都会被同源策略破坏），因此本仓库用原生 Kotlin 重写了启动链路：

```mermaid
flowchart LR
  A[MainActivity] --> B[LocalServer<br/>127.0.0.1:18888]
  B --> C[APK assets/<br/>1.3 GB 资源]
  B --> D[filesDir/saves/<br/>磁盘存档]
  A --> E[WebView<br/>加载 http://127.0.0.1:18888/]
  E --> B
```

关键设计：

| 设计 | 原因 |
| --- | --- |
| 内置 HTTP 服务器，而非 `file://` | 游戏用相对路径 `fetch`、Web Worker、WASM 与 IndexedDB，必须有真实 origin |
| 固定端口 `18888` | WebView 的 `localStorage` / `IndexedDB` 按 origin 隔离，端口变化等于换存档域 |
| 资源零解压直读 | 用 `AssetFileDescriptor.startOffset` + `RandomAccessFile` 直接读 APK 内偏移，实现 HTTP `Range`，不做二次解压、不额外占 1.3 GB |
| 全部媒体扩展名 `noCompress` | 未压缩的 APK 条目才能拿到文件偏移；被压缩的条目无法零拷贝读取 |
| `/api/local-save` 写入私有目录 | 与上游三层防丢一致：磁盘存档 + IndexedDB 镜像 + `localStorage` |

---

## 工程结构

```
android/
├── settings.gradle.kts            # 仓库源（阿里云镜像 + google/mavenCentral）
├── build.gradle.kts               # AGP 8.13 / Kotlin 2.2
├── gradle.properties
├── local.properties               # 本机 SDK 路径（不入库）
├── scripts/
│   └── prepare-assets.mjs         # 合并 Portable 资源 + dist 构建产物 → android/game
├── game/                          # 组装产物，约 1.4 GB（不入库）
└── app/
    ├── build.gradle.kts           # 包名、minSdk 26、noCompress、assets 源目录
    └── src/main/
        ├── AndroidManifest.xml    # 回环明文流量白名单、横竖屏自适应、largeHeap
        ├── java/com/altirkie/tsukihime/
        │   ├── MainActivity.kt    # WebView 壳：全屏沉浸、外链拦截、退出确认
        │   └── LocalServer.kt     # 本机 HTTP/1.1 服务器（静态 + Range + 存档 API）
        └── res/                   # 主题、图标、网络配置
```

前端部分（仓库根目录）与上游完全一致，未做改动：

```
src/            # React 19 + Vite 前端（引擎在 src/engine，功能在 src/features）
public/         # 图标、manifest、四语剧本骨架
tsukiweb-common/# 引擎公共库（file: 依赖）
```

---

## 构建步骤

### 1. 准备前端构建产物

```bash
npm install
npm run build          # 产出 dist/（约 2.5 MB，不含影音资源）
```

### 2. 下载并解压 1.3 GB 资源

从上游 Releases 下载 **`Tsukihime-Remaster-AllAges-v1.9.10-Portable.zip`**（约 1.35 GB，SHA-256 `76ce237d16bb4442c710bf1e3592f0c66066e31fab6f8af8db586412e637d843`），完整解压：

```bash
unzip Tsukihime-Remaster-AllAges-v1.9.10-Portable.zip -d portable/
# 解压后得到 portable/Tsukihime-Remaster-AllAges-v1.9.10/app/{remake-assets,remake-voice,static,...}
```

### 3. 组装 Android 资源目录

```bash
TSUKI_PORTABLE_DIR=/绝对路径/portable/Tsukihime-Remaster-AllAges-v1.9.10 \
  node android/scripts/prepare-assets.mjs
```

脚本把整合包的 `app/` 与 `dist/` **合并**写入 `android/game/`（`dist` 覆盖同名文件，资源目录只补缺失），并校验 `remake-assets` / `remake-voice` / `static` 三个目录存在。输出应接近 **1.4 GB**。

### 4. 构建 APK

```bash
cd android
export JAVA_HOME=/path/to/jdk-21      # 需要 JDK 17–21
./gradlew assembleRelease            # 或 assembleDebug
```

产物：

```
android/app/build/outputs/apk/release/app-release.apk   # 约 1.4 GB
```

> 首次构建会下载 AGP / Kotlin 依赖；`mergeAssets` 需要复制 1.4 GB 到 `build/intermediates`，耗时数分钟属正常。
> `release` 当前使用 debug 签名（可直接侧载安装）。如需正式签名，在 `app/build.gradle.kts` 中添加 `signingConfigs.release` 并替换 `buildTypes.release.signingConfig`。

### 5. 应用内更新（双源）

APK 内置更新检查，启动 20 秒后自动查询一次（6 小时内不重复）：

| 源 | 默认 | 清单地址 |
| --- | --- | --- |
| NAS 镜像 | ✅ | `https://nas.rikbyte.com:8443/d/tsukihime-remaster/latest.json` |
| GitHub Releases | 可选 | `https://github.com/.../releases/latest/download/latest.json` |

在「发现新版本」对话框点「切换来源」即可在两者间切换；选择持久化在 `tsukihime_update` SharedPreferences。

**界面入口**：游戏右上角有一个半透明的圆形按钮（默认 `⟳`）。单击检查更新，长按切换更新源；
有已下载未安装的包时图标变成 `⤓`，单击直接续装。退出确认框里也有「检查更新」。

**下载**：
- 安装包落在 `filesDir/updates/`（不是 `cacheDir`，系统清缓存不会删掉）
- 支持 HTTP Range 续传，中断后继续而不必重下 1.4 GB
- 进度推送到通知栏（频道「更新下载」），对话框可点「后台下载」退出继续玩
- 完成后按 `latest.json` 的 `sha256` 校验，再经 FileProvider 拉起系统安装器

**授权中断会自愈**：首次安装需要「安装未知应用」权限，跳转设置页时待安装状态已持久化。
授权后返回应用，`onResume` 自动续上安装，不需要重新下载。

### 6. 签名

`android/keystore/tsukihime.jks` 是固定签名（release 与 debug 共用），密码见 `app/build.gradle.kts`。
这样本地构建与 CI 产物可以互相覆盖安装 —— 应用内更新依赖这一点。

> [!WARNING]
> **旧版本需卸载一次**：2026-12-24 及更早的 APK 使用 CI 临时 debug keystore，签名与新版本不同，
> 覆盖安装会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。装过那些版本的设备需要先卸载
> （存档可在游戏内导出 `.thfull`，或用 `adb shell run-as ... cat files/saves/` 取出）。

密钥公开意味着他人可以伪造同名 APK；本项目免费非营利，接受该风险。
若将来上架或商用，必须换成私密 keystore 并同时更换包名。

### 7. 安装


```bash
adb install -r android/app/build/outputs/apk/release/app-release.apk
```

或把 APK 传到手机，允许「安装未知来源应用」后直接安装。安装需要约 1.5 GB 可用空间。

### 8. 同步到 NAS（可选）

```bash
bash android/scripts/sync-to-nas.sh
```

按 `recording-timer` 的目录约定写入 Alist 根存储的 `/tsukihime-remaster/`：APK、`SHA256SUMS` 与 `BUILD.md`（版本、校验和、构建命令、运行时说明）。脚本要求外置盘 `/Volumes/Untitled` 已挂载，否则直接报错退出。

---

## 存档位置与协议差异

### 存档位置

| 层 | 位置 | 说明 |
| --- | --- | --- |
| 磁盘主存档 | `/data/data/com.altirkie.tsukihime.remaster/files/saves/tsukihime_autosave.thfull` | 原子写入（`.tmp` → rename），刷盘 `fsync` |
| 磁盘备份 | 同目录 `tsukihime_autosave.thfull.bak` | 损坏自愈；删除时保留 `.erased.bak` |
| 浏览器镜像 | WebView 的 `localStorage` + `IndexedDB`（origin `http://127.0.0.1:18888`） | 清空 App 数据才会丢失 |

游戏内「进阶设置 → 导入 / 导出数据」仍可生成与上游互通的 `.thfull` 存档文件（导出落到系统下载目录）。

> 卸载 App 会一并删除私有目录中的存档。跨设备迁移请先在游戏内导出 `.thfull`。

### 与上游本机服务器的协议差异

端口、路径与 API 语义保持一致，便于存档互通：

| 项 | 上游 `local_server.py` / `.ps1` | 本 Android 版 `LocalServer.kt` |
| --- | --- | --- |
| 监听 | 固定 `18888`，可 `--lan` 绑 `0.0.0.0` | 固定 `127.0.0.1:18888`，被占用时递增至 `18911`；不提供局域网模式 |
| 资源来源 | 磁盘上的 `app/` 目录 | APK `assets/`，按文件偏移直读 |
| 静态服务 | Range、ETag/304、Gzip、immutable 缓存 | Range、ETag/304、immutable 缓存；**无 Gzip**（回环传输，收益为零） |
| `/api/ping` | `{"ok":1,"tsukiLocalServer":1}` | 相同 |
| `/api/local-save` | GET / POST / DELETE / OPTIONS，原子写盘 + `.bak` | 相同语义，写入 App 私有目录 |
| `/api/fonts` | 读 `app/fonts/`，支持 `?versions=1` | 读 `assets/fonts/`，版本号取资源长度 |
| `/fonts/*` | 静态文件，不可变缓存 | 相同 |
| 存档体积上限 | 16 MB | 16 MB |

若 `18888` 被其它进程占用而回退到其它端口，`localStorage` 会落在新 origin；此时磁盘存档（`/api/local-save`）仍会通过三层合并逻辑自动恢复进度。

---

## 已知限制

- **系统要求**：Android 8.0（API 26）及以上，且 System WebView 为较新版本（游戏使用 ES2022、WASM、Web Worker）。
- **体积**：APK 约 1.4 GB。Google Play 的 base 包限制不适用于侧载，但无法上架。
- **首次启动**：无解压等待，但系统安装 1.4 GB APK 本身需要时间。
- **低配设备**：`largeHeap` 已开启；1 GB RAM 以下的旧机型可能因 WebView 内存不足闪退。
- **不支持**：上游的 `--lan` 手机局域网直连（Android 端本身就是本体）、Termux / a-Shell 启动脚本。

---

## 版权与致谢

- **原作版权**：《月姬》原作、角色、剧本与音乐版权归 **TYPE-MOON** 所有。请支持官方正版《月姬 -A piece of blue glass moon-》。
- **重制版制作**：ALTIRKIE；**中文文本**：月姬野人汉化组、假面骑士、朱月临时汉化组。
- **引擎**：[tsukiweb-public](https://github.com/requinDr/tsukiweb-public)（MIT License）；本仓库的 Android 封装代码同样以 MIT License 发布。
- **非营利声明**：仅供个人技术学习与同人交流，永久免费，严禁商业用途、收费分发或倒卖。本仓库不包含游戏影音资源，构建所需资源请自行从上游 Releases 获取。

---

## 许可

- 前端与引擎源码：MIT（见 [LICENSE](LICENSE)）
- 游戏资源：版权归 TYPE-MOON 及相关权利人，不在本仓库中分发
