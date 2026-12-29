# 架构与模块

## 模块分层与依赖图

应用入口 [WhispApp.kt](../app/src/main/java/app/whisp/WhispApp.kt) 通过扁平的 `AppGraph` 按需装配核心依赖，组件间保持单向无环依赖：

```mermaid
flowchart TD
    UI["Compose UI + Navigation 3 (app.whisp.ui)"]
    PB["PlaybackCoordinator / PlaybackService (app.whisp.playback)"]
    SYNC["LibrarySync / ScanWorker"]
    LIB["LibraryStore"]
    OFF["OfflineStore"]
    IMG["WhispImages (Coil 3)"]
    ROUTE["MediaSourceRouting (Media3 Cache / DownloadManager)"]
    SRC["SourceRegistry"]
    DB["Room LibraryDatabase (v6 + FTS4)"]
    SET["SettingsStore (DataStore) & SecretStore (Keystore)"]
    PROTO["Local SAF / libsmb2 JNI / libnfs JNI / WebDAV / ASMR.ONE / DLsite"]

    UI --> PB
    UI --> LIB
    UI --> SYNC
    UI --> OFF
    UI --> IMG
    UI --> SET
    PB --> LIB
    PB --> IMG
    PB --> SET
    PB --> ROUTE
    SYNC --> LIB
    SYNC --> SRC
    SYNC --> OFF
    SYNC --> IMG
    OFF --> LIB
    OFF --> ROUTE
    OFF --> IMG
    LIB --> DB
    LIB --> SRC
    LIB --> ROUTE
    IMG --> DB
    IMG --> SRC
    ROUTE --> SRC
    SRC --> SET
    SRC --> PROTO
```

| 模块 / 包 | 主要文件 | 职责 |
| --- | --- | --- |
| `:core:model` | `MediaFormats.kt`, `TextEncoding.kt`, `DlsiteDetails.kt`, `SmbAddress.kt`, `NfsAddress.kt`, `AudioDeviceMonitor.kt`, `ShakeDetector.kt`, `WhispClock.kt` | 纯领域模型、格式与编码检测、网络路径编解码、时钟与音频路由/摇一摇状态机 |
| `:core:native` | `CMakeLists.txt`, `nfs_bridge.cpp`, `smb_bridge.cpp`, `dsp_bridge.cpp`, `NfsNative.kt`, `SmbNative.kt`, `DspNative.kt` | `libnfs 8.0.1`、`libsmb2 7.0.0`、ARM64 NEON DSP、无 STL JNI 桥接与主机 ASan/UBSan 测试 |
| `:app` 入口 | `WhispApp.kt`, `MainActivity.kt`, `DlsiteLoginActivity.kt` | `AppGraph` 装配、画中画（PiP）、窗口隐私与锁屏保护、DLsite 登录容器 |
| `:app` 数据 | `LibraryDatabase.kt`, `LibraryStore.kt`, `LibrarySync.kt`, `SmbClient.kt`, `NfsClient.kt`, `MediaSourceRouting.kt` | Room v6（FTS4、Paging 3、`track_state`、歌单与复合索引）、JSON DataStore、SMB/NFS 连接池与离线存储 |
| `:app` 播放 | `PlaybackService.kt`, `PlaybackRuntime.kt`, `PlaybackAudioPolicy.kt`, `PlaybackCoordinator.kt`, `PlaybackControllers.kt`, `WhispAudioProcessor.kt`, `OfflineService.kt` | `MediaLibraryService`、播放运行时与策略仲裁、ExoPlayer 生命周期、DSP、硬件卸载、A–B 循环与睡眠定时 |
| `:app` 界面 | `WhispRoot.kt`, `WindowExperiencePolicy.kt`, `LibraryPage.kt`, `DetailPage.kt`, `PlayerPage.kt`, `PlayerControls.kt`, `PlayerSubtitlePane.kt`, `WhispIcons.kt` | Compose 界面、窗口/亮度策略、Paging 3 分页列表、Navigation 3 与本地矢量图标 |
| `:benchmark` | `BaselineProfileGenerator.kt`, `StartupBenchmark.kt` | Macrobenchmark 冷启动基准与 Baseline Profile 采集 |

## 数据存储

### Room 数据库（Schema v6）

定义在 [LibraryDatabase.kt](../app/src/main/java/app/whisp/data/LibraryDatabase.kt)，导出的 Schema 位于 `app/schemas/app.whisp.data.LibraryDatabase/`。

| 表 | 说明 |
| --- | --- |
| `sources` | 来源配置（`local` / `smb` / `nfs` / `webdav` / `asmrone` / `dlsite`）、加密凭据、上次扫描时间与错误 |
| `works` / `works_fts` | 作品元数据及 FTS4 索引（`sourceId` 为 `ON DELETE SET NULL`） |
| `tracks` / `tracks_fts` | 音视频轨条目及 FTS4 索引（外键级联删除） |
| `track_state` | 单曲播放进度、字幕偏移与主/副字幕选择（外键指向 `tracks(id)` 级联删除） |
| `attachments` / `attachments_fts` | 字幕、台本、图片与 PDF 附赠资料及 FTS4 索引 |
| `progress` | 每部作品的最新播放位置（`workId` 为主键，首页由 SQL 聚合视图计算进度占比） |
| `bookmarks` | 时间点书签与带 `endMs` 的区间书签 |
| `dlsite_metadata` | 按作品缓存的 DLsite 详情、创作者、标签与评分 |
| `dlsite_purchases` | 按 DLsite `sourceId` 隔离缓存的已购目录 |
| `playlists` / `playlist_items` | 跨作品歌单与曲目/区间条目 |
| `orphan_offline_cache` | 移除来源后保留的离线作品超过 800 部时的溢出关联表 |

### 身份与状态管理

- **稳定 ID**：对规范标识串计算 SHA-256 并取前 128 位十六进制。本地与 NAS 作品按 `$sourceId|$root` 生成，记录 `originalTitle` / `originalArtist`，刷新来源时保留手动修改过的标题、声优与封面。
- **全局设置（`SettingsStore`）**：基于 `DataStore<AppPreferences>`（JSON 序列化），保存全局开关、按耳机设备听感配置（最多 24 组）和 ASMR.ONE 搜索历史（最多 20 条）。
- **进度写入（`ProgressWriter`）**：按 `workId` 合并 150 ms 内的连续进度回调；暂停、切曲、退出与定时停止调用 `saveImmediate()` 立即落盘，失败时退避重试。
- **缓存与离线**：在线播放使用 Media3 `SimpleCache` + `AdjustableCacheEvictor`（支持运行时修改 64–512 MiB 上限）；离线音视频由 Media3 `DownloadManager` 与 `OfflineService` 管理，附赠资产写入 `files/offline/assets/`；封面与图片由 Coil 3 缓存管理。

## 播放引擎与音频管线

- **播放服务**：`PlaybackService` 继承 Media3 `MediaLibraryService`，在 `onConnect` 校验控制器身份，对外暴露媒体控制与最近收听续播目录。
- **音频处理器（`WhispAudioProcessor`）**：
  - 支持 16-bit PCM 与 Float PCM；参数以 `@Volatile` 存储，切换在下一帧生效。
  - 仅开启声道互换或单声道合并时走 16-bit 整数快路径；开启夜间防炸耳柔化时在低电平段施加约 +3 dB 增益补偿，高于阈值时按 4:1 压缩并软削波限幅。
- **硬件卸载（`AudioOffload`）**：Android 10（API 29）及以上默认启用硬件卸载；仅在 A–B 循环、需要 AP 精确调度的睡眠定时或音频 DSP 生效时关闭。无缝衔接或变速播放时按需声明硬件能力要求，设备不支持时回退软件路径。
- **缓冲与重试**：`WhispLoadControl` 对流式播放采用 25s–180s 缓冲窗口（本地 15s–60s），内存上限 32 MiB；`WhispLoadErrorHandlingPolicy` 对瞬时网络错误最多退避重试 5 次，对鉴权或 401/403/404/410 等错误快速失败。
- **睡眠定时（`SleepTimerController`）**：获授 `SCHEDULE_EXACT_ALARM` 时使用 `AlarmManager.setExactAndAllowWhileIdle`；未获精确闹钟权限时，长定时前段使用非精确闹钟保持硬件卸载，尾段交由协程精确淡出；淡出窗口内申请短时 `PARTIAL_WAKE_LOCK` 按二次曲线衰减音量。
- **字幕与视频**：VTT / SRT 复用 Media3 解析器，LRC 与 ASS/SSA 使用自研解析；`TextEncoding` 按 BOM → 严格 UTF-8 → Windows-31J / GB18030 打分判定编码。视频通过 Media3 `PlayerSurface` 渲染，进入后台或只听模式时关闭视频轨道。

## 来源协议边界

| 来源 | 实现 | 约束 |
| --- | --- | --- |
| 本地目录 | `LocalDirectory` | SAF `DocumentsContract` 持久化目录授权，单来源上限 100,000 条目 |
| SMB 2/3 | `SmbClient` + `libwhisp_smb.so` | 只读访问，默认强制 SMB3 加密；共用 `RemoteFileDataSource` 支持 64 位偏移随机读；空闲 30 秒回收连接池 |
| NFS | `NfsClient` + `libwhisp_nfs.so` | NFS 3 / 4.0 / 4.2（TCP + `AUTH_SYS`），扫描最多 4 并发连接，读取使用 256 KiB 缓冲 |
| WebDAV | `WebDavClient`（OkHttp + SAX） | 远程强制 HTTPS；禁用 DTD/外部实体防 XXE；最多 6 次同根目录内重定向 |
| ASMR.ONE | `AsmrOneClient` + `AsmrCatalogController` | 独立网络配置与站点 Referer；按需入库，最多缓存 6 个分页作用域 |
| DLsite | `DlsiteClient` + `DlsiteAccountClient` | 优先请求官方完整 JSON 接口并回退 AJAX 键值接口；会话 Cookie 加密存储并校验受信任域名；诊断日志在内存中保留最近 64 次请求摘要 |

## 技术栈

直接依赖版本统一维护在 [gradle/libs.versions.toml](../gradle/libs.versions.toml)：

- **UI**：Jetpack Compose、Material 3 `1.5.0`、Navigation 3、Coil 3
- **媒体与后台**：AndroidX Media3、Paging 3、WorkManager、Room、DataStore、ProfileInstaller / Macrobenchmark
- **网络与原生**：OkHttp 5、Okio、kotlinx.serialization、Jsoup、`libsmb2 7.0.0`、`libnfs 8.0.1`
- **SDK 范围**：`compileSdk = 37.2`、`targetSdk = 36`、`minSdk = 28`，仅支持 64 位 ABI，Kotlin 开启 `allWarningsAsErrors = true`
