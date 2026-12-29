# Whisp

面向本地文件、NAS 与在线目录的 Android 音视频播放器，侧重音声、ASMR 与带字幕媒体的收听与阅读体验。

- **运行要求**：Android 9.0（API 28）及以上，64 位架构（`arm64-v8a` / `x86_64`）
- **许可证**：[LGPL-3.0-or-later](LICENSE)

## 功能

- **多来源作品库**
  - 本地目录（SAF）、SMB 2/3、NFS 3 / 4.0 / 4.2、HTTPS WebDAV
  - DLsite 已购音声同步（通过官方页面使用 viviON ID 登录）
  - ASMR.ONE / 自建 Kikoeru 目录浏览、筛选、节点测速与账号同步
  - 按来源、收听状态、声优/社团、标签与字幕筛选；支持系列、跨作品歌单、个人标签、全文搜索与多录音版本偏好
- **播放与夜间听感**
  - 夜间防炸耳柔化（轻柔 / 标准 / 强力）、80 Hz 低切、左右声道互换 / 平衡 / 单声道合并、按作品记忆音量补偿、按耳机自动记忆听感配置
  - 精细拖动进度条（拖动时纵向拉出可切换至 60 秒窗口并预览字幕与书签刻度）
  - 时间点与区间书签、A–B 循环、助眠定时停止（支持淡出与起睡锚点）、摇一摇延长定时、床头微光模式、外放前确认
- **字幕、台本与视频**
  - 支持 VTT、LRC、SRT、ASS/SSA 字幕及自动双语配对、外挂字幕导入、跨源复用字幕、±10 秒时间轴微调与整部作品台词搜索
  - 自动识别 UTF-8、UTF-16、Shift_JIS（Windows-31J）与 GB18030，可手动切换编码
  - 支持 TXT 台本、图片与 PDF 附赠资料；音视频共用队列、进度与离线下载，支持画中画、全屏手势与只听声音模式
- **离线、备份与隐私**
  - 支持整部作品或单曲离线下载（移除来源后已离线文件仍可播放）、可调在线缓存上限（64–512 MiB）
  - 本地 JSON 导出/恢复与每日定时备份（不含密码与账号 Cookie）
  - 通知封面与标题隐藏、最近任务预览隐藏、应用锁（生物识别 / 锁屏密码）；凭据与会话使用 Android Keystore（AES-GCM）加密存储在本机

## 支持的格式与来源

| 类别 | 范围 |
| --- | --- |
| 音频 | `MP3`、`M4A`、`FLAC`、`WAV`、`OGG`、`OPUS`、`AAC`（取决于设备解码器） |
| 视频 | `MP4`、`M4V`、`MKV`、`WebM`、`MOV`、`3GP`、`TS`、`M2TS`、`MPG`、`MPEG` |
| 字幕与资料 | 字幕：`VTT`、`LRC`、`SRT`、`ASS`、`SSA`；台本/附件：`TXT`、`JPG`、`JPEG`、`PNG`、`WebP`、`PDF` |
| 来源 | 本地目录（SAF）、SMB 2/3、NFS 3 / 4.0 / 4.2、HTTPS WebDAV、DLsite 已购库、ASMR.ONE |

## 目录规则与网络来源

### 目录识别示例

以下路径和编号均为合成示例：

```text
示例系列/
  RJ00000001 测试作品/
    音频/
      01_示例音轨.mp3
      01_示例音轨.mp3.vtt        # 双扩展名或同名 .vtt / .lrc / .srt / .ass 自动匹配
      01_示例音轨.zh.vtt         # 带语言后缀的字幕可作为双语候选
    台本/
      01_示例音轨.txt
    特典/
      封面.png                   # 含「封面 / cover / folder」关键词的图片优先作为封面
```

- 同编号的多层包装目录会合并为同一部作品；不同编号的嵌套作品会分别识别。
- 路径含 `附赠 / 特典 / おまけ / omake / bonus / extra` 的音轨与文本归入附赠分组。

### 网络来源说明

| 来源 | 示例 | 说明 |
| --- | --- | --- |
| SMB 2/3 | `smb://nas.example/media/Audio/` | 只读访问，支持自定义端口与 `域\用户名`；默认要求 SMB3 加密，老旧 NAS 可勾选「允许未加密的局域网共享」。 |
| NFS | `nfs://nas.example/media/Audio` | 支持 NFS `3`、`4.0`、`4.2`，可配 UID/GID（默认 `65534:65534`），使用 TCP 与 `AUTH_SYS` 只读挂载。NAS 导出需允许非特权客户端端口。 |
| WebDAV | `https://dav.example/media/Audio/` | 远程服务要求 HTTPS，采用 Basic 认证，仅跟随同根目录内的重定向。 |
| DLsite | 来源 → 添加来源 → DLsite | 使用官方登录页通过 viviON ID 同步已购库；已购页可导出最近 64 次请求的脱敏诊断日志。 |
| ASMR.ONE | 来源 → 添加来源 → ASMR.ONE | 支持官方镜像测速切换或自建 Kikoeru 服务器；刷新作品时保留用户手动编辑过的标题、声优与封面。 |

## 从源码构建

### 环境要求

| 工具 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 21 | Gradle 运行需要 JDK 21，编译目标为 Java 17 |
| Gradle | 9.9.4 | 由 `./gradlew` 固定并校验 SHA-256 |
| Android SDK | Platform 37.2 | `compileSdk = 37.2`、`targetSdk = 36`、`minSdk = 28` |
| Build Tools | 37.0.0 | 通过 Android SDK Manager 安装 |
| Android NDK | `30.0.16248370` | 编译 `libnfs`、`libsmb2`、JNI 桥接与 NEON DSP |
| CMake | `3.31.6` | 使用 SDK 内 `cmake;3.31.6` 或在 `local.properties` 配置 `cmake.dir` |

Debian / Ubuntu 基础依赖：

```sh
sudo apt-get install openjdk-21-jdk-headless adb cmake ninja-build clang-format-19
```

构建原生库时，CMake 默认按固定提交和 SHA-256 下载 `libnfs 8.0.1` 与 `libsmb2 7.0.0` 源码，离线构建方式见 [docs/NATIVE.md](docs/NATIVE.md)。

### 常用命令

```sh
# 构建 Debug APK、运行单测和 Lint
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug

# 仅编译单一 ABI 并配合 ccache 加速日常开发
./gradlew -Pccache -Pabis=arm64-v8a :app:assembleDebug

# 构建全部 64 位分架构 + 通用 Release APK
./gradlew -PsplitApks :app:assembleRelease :app:lintRelease

# 格式化与完整检查
./gradlew fmt
./gradlew qualityCheck
```

产物输出位置：
- Debug：`app/build/outputs/apk/debug/`
- Release：`app/build/outputs/apk/release/`（本机配置 Git 忽略的 `.signing/signing.properties` 后自动签名，详见 [docs/RELEASING.md](docs/RELEASING.md)）

## 文档

- [架构与模块](docs/ARCHITECTURE.md)
- [构建与质量检查](docs/QUALITY.md)
- [测试说明](docs/TESTING.md)
- [原生依赖（libnfs / libsmb2 / NEON DSP）](docs/NATIVE.md)
- [发布流程](docs/RELEASING.md)

## 数据与隐私

- 作品索引、播放进度、书签与下载副本仅保存在本机，已关闭系统云备份（`allowBackup="false"`）。
- SMB / WebDAV 密码与 DLsite 会话 Cookie 经 Android Keystore（AES-GCM）加密存储，不写入媒体 URI。
- SMB 与 NFS 仅执行只读挂载与读取；WebDAV 禁用 DTD/XXE 并限制跨源重定向；`MediaLibraryService.onConnect` 校验外部控制器身份。

## 许可证

Whisp 源码采用 [LGPL-3.0-or-later](LICENSE)。

- 版权与第三方声明见 [NOTICE](NOTICE)
- LGPL v3 引用的 GPL v3 正文见 [COPYING](COPYING)
- `libnfs 8.0.1`（LGPL-2.1-or-later / BSD）与 `libsmb2 7.0.0`（LGPL-2.1-or-later）的源码与重建步骤见 [docs/NATIVE.md](docs/NATIVE.md)
