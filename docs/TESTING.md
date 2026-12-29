# 测试说明

自动化测试全部使用合成数据，设备集成测试默认运行在独立包名 `app.whisp.smoketest` 下，不影响已安装的正式版数据；外部实网探针默认跳过，仅在传参时启用。

## 测试分层

| 层级 | 命令 | 环境 | 覆盖内容 |
| --- | --- | --- | --- |
| 领域模型单测（`:core:model`） | `./gradlew :core:model:testDebugUnitTest` | 主机 / CI | 音频路由、摇一摇状态机、路径编解码、格式与多编码检测 |
| 主机 JNI 消毒器测试 | `./gradlew nativeHostTest` | 主机 / CI | 以 stub 编译 `nfs_bridge_test.cpp`、`smb_bridge_test.cpp`、`dsp_bridge_test.cpp`，启用 ASan + UBSan |
| 应用层 JVM 单测 | `./gradlew :app:testDebugUnitTest` | 主机 / CI | 模块单测、Pairwise 组合矩阵、SQL 差分 Oracle、Schema 迁移与状态机随机游走（可传 `-Dwhisp.stressSeeds=500`） |
| 真实 Samba 合同测试 | `WHISP_SMB_TEST_CONFIG=... ./gradlew :app:testDebugUnitTest --tests app.whisp.data.SmbServerTest` | 主机 + 只读 Samba | 鉴权、扫描、> 4 GiB 随机读与连接复用 |
| 隔离设备测试（`smoke`） | `./gradlew -PsmokeTest :app:assembleSmoke :app:assembleSmokeAndroidTest` + `adb shell am instrument` | 真机 / 模拟器 | 独立包名 `app.whisp.smoketest` 运行设备集成测试 |
| Debug 设备测试 | `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest` + `adb shell am instrument` | 测试设备 / 模拟器 | 本机 WebDAV 服务与系统 SAF 目录授权 |
| DLsite 实时探针 | 见下文参数 | 测试设备 + 网络 | 默认跳过，传 `probeRj` 或 `probeDlsiteAccount` 手动诊断接口兼容性 |

## 主机端测试

```sh
./gradlew nativeHostTest
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:testDebugUnitTest --tests app.whisp.data.LibraryIndexerTest
```

应用层 JVM 测试按模块组织：
- **数据与存储（`app.whisp.data.*`）**：`LibraryIndexerTest`、`LibraryDatabaseTest`、`LibraryMigrationTest`、`LibraryBackupTest`、`SettingsStoreTest`、`OfflineStoreTest`、`ProgressWriterTest`、`SubtitleTimelineTest`、`TextEncodingTest`、`TrackSectionsTest`、`StableIdTest`、`PlaybackQueueTest`、`PrecisionScrubberTest`、`SecretStoreTest`
- **网络与来源协议（`app.whisp.data.*`）**：`SmbAddressTest`、`SmbDataSourceTest`、`NfsAddressTest`、`NfsClientTest`、`RemoteTransportTest`、`WebDavClientTest`、`AsmrOneClientTest`、`AsmrSearchTest`、`AsmrLibrarySyncTest`、`DlsiteClientTest`、`DlsiteDetailsTest`、`DlsiteAccountClientTest`、`DlsiteFileTreeTest`、`DlsiteDataSourceTest`、`DlsiteSessionTest`
- **播放引擎（`app.whisp.playback.*`）**：`WhispAudioProcessorTest`、`AudioOffloadTest`、`LoopStateTest`、`SleepTimerControllerTest`、`PlaybackRuntimeTest`
- **界面与系统（`app.whisp.ui.*` / `app.whisp.*`）**：`VisualHelpersTest`、`WhispTextFieldPasswordTest`、`BookmarkDraftTest`、`SubtitleFollowTest`、`WhispRouteTest`、`PlayControlLabelTest`、`ShortTitleTest`、`DlsiteFreshnessTest`、`LibraryBrowsingTest`、`SystemCapabilitiesTest`
- **组合与状态机测试（`app.whisp.combinatorial.*`）**：
  - `CombinationRegressionTest`：跨特性交互回归
  - `PlaybackPolicyMatrixTest`、`DspCombinatorialMatrixTest`、`WindowExperiencePolicyMatrixTest`：基于 `PairwiseGenerator` 的成对组合覆盖及 Robolectric Compose 应用锁测试
  - `LibraryQueryOracleTest`、`LibrarySchemaMigrationMatrixTest`：Room `pagingWorks` SQL 差分验证与 `app/schemas/` JSON 迁移验证（v1→v6、v3→v6、v5→v6）
  - `PlaybackStatefulModelTest`、`LibraryLifecycleStatefulModelTest`：依托 `FakeClock`、`FakePlayer`、`TestWhispEnv` 的随机动作序列与不变量校验

## 生成合成媒体样本

部分设备测试和真实 Samba 测试需要本地生成的静音样本。输出目录须放在 Git 忽略的 `fixtures/` 或仓库外部：

```sh
sudo apt-get install -y ffmpeg

# 常规样本（约 31 分钟 / 71 MiB 静音 MP3 + 纯色封面 + 台本）
python3 tools/prepare-device-fixture.py --output fixtures/device

# SMB 偏移测试样本（额外生成 > 4 GiB 稀疏文件）
python3 tools/prepare-device-fixture.py --output fixtures/samba --smb

# NFS 测试样本（含 emoji WAV、VTT、封面、循环符号链接与 > 4 GiB large.bin）
python3 tools/prepare-device-fixture.py --output fixtures/nfs --nfs
```

仓库内置的两个合成测试视频（`app/src/androidTest/assets/video-example.mp4`、`video-portrait-example.mp4`）由以下命令生成，其 SHA-256 由公开内容检查脚本固定校验：

```sh
ffmpeg -f lavfi -i 'color=c=0xEE9EBE:s=320x180:r=12' -f lavfi -i 'anullsrc=channel_layout=stereo:sample_rate=44100' -t 40 -c:v libx264 -preset veryfast -crf 30 -pix_fmt yuv420p -c:a aac -b:a 32k -movflags +faststart -metadata title='Whisp synthetic video fixture' app/src/androidTest/assets/video-example.mp4
ffmpeg -f lavfi -i 'color=c=0xEE9EBE:s=180x320:r=12' -f lavfi -i 'anullsrc=channel_layout=stereo:sample_rate=44100' -t 40 -c:v libx264 -preset veryfast -crf 30 -pix_fmt yuv420p -c:a aac -b:a 32k -movflags +faststart -metadata title='Whisp synthetic portrait video fixture' app/src/androidTest/assets/video-portrait-example.mp4
```

## 隔离设备测试（`smoke`）

`-PsmokeTest` 构建独立的 `app.whisp.smoketest` 安装包（启用 R8 并附加 `app/smoke-proguard-rules.pro`）：

```sh
./gradlew -PsmokeTest :app:assembleSmoke :app:assembleSmokeAndroidTest
adb install -r app/build/outputs/apk/smoke/app-smoke.apk
adb install -r app/build/outputs/apk/androidTest/smoke/app-smoke-androidTest.apk

adb shell pm clear app.whisp.smoketest
adb shell am instrument -w \
  -e class app.whisp.PerformanceIntegrationTest \
  app.whisp.smoketest.test/androidx.test.runner.AndroidJUnitRunner
```

运行设备测试前请保持屏幕解锁。以下测试仅使用内置合成样本或本机 MockWebServer：

| 测试类 | 验证内容 |
| --- | --- |
| `PerformanceIntegrationTest` | 列表滚动、首屏渲染与资源占用 |
| `SystemMediaIntegrationTest` | 媒体通知、媒体按钮、隐私遮罩与续播 |
| `SystemUiIntegrationTest` | 边到边系统栏与窗口隐私标志 |
| `MotionNavigationIntegrationTest` | 共享封面转场、返回手势与减少动效 |
| `StorageIntegrationTest` | 缓存统计、上限调整与清理 |
| `VideoPlaybackIntegrationTest` | 视频渲染、SRT 字幕、全屏旋转、只听模式与离线播放 |
| `AsmrOneIntegrationTest` | 在线目录分页、搜索、按需入库、字幕、下载与凭据隔离 |
| `DlsiteLibraryIntegrationTest` | 已购作品检索、退出清理与诊断导出 |
| `DlsiteLoginLifecycleIntegrationTest` | 登录页配置变更与重建 |
| `DlsiteScanLifecycleIntegrationTest` | 重新登录与扫描并发时的会话归属 |
| `LibraryMigrationIntegrationTest` | 真机 SQLite v1→v6 升级、FTS4 与外键级联 |
| `RepositoryMutationIntegrationTest` | 扫描刷新、作品编辑、离线删除与封面更新并发安全 |
| `PlaybackRegressionIntegrationTest` | 续播恢复、曲末 A–B 循环与部分离线队列 |
| `PlaybackSubtitleRetryIntegrationTest` / `PlayerStateUiIntegrationTest` | 字幕重试与播放器队列状态同步 |
| `SourceNavigationIntegrationTest` | 来源页面导航与表单草稿保留 |

## 真实网络存储测试

### Samba（SMB 2/3）

1. 将 `prepare-device-fixture.py --output fixtures/samba --smb` 生成的样本放入专用只读共享。
2. 在 Git 忽略的本地文件（如 `.signing/smb-test.properties`）中写入 `root`、`username`、`password`、`fixture`。
3. 运行 JVM 合同测试或设备端测试：

```sh
export WHISP_SMB_TEST_CONFIG="$PWD/.signing/smb-test.properties"
./gradlew :app:testDebugUnitTest --tests app.whisp.data.SmbServerTest

adb shell am instrument -w \
  -e class app.whisp.SmbIntegrationTest \
  -e smbRoot "smb://nas.example/test-share/" \
  -e smbUser "testuser" \
  -e smbPassword "testpass" \
  app.whisp.smoketest.test/androidx.test.runner.AndroidJUnitRunner
```

### NFS（3 / 4.0 / 4.2）

`NfsIntegrationTest` 与 `NfsSourceUiIntegrationTest` 通过 `-e nfsRoot` 指定专用合成 NFS 导出目录：

```sh
adb shell am instrument -w \
  -e class app.whisp.NfsIntegrationTest \
  -e nfsRoot "nfs://nas.example/export/whisp-fixture" \
  app.whisp.smoketest.test/androidx.test.runner.AndroidJUnitRunner
```

## Debug 设备测试（WebDAV 与 SAF）

`PlaybackIntegrationTest`（本机 WebDAV）与 `LocalImportIntegrationTest`（系统 SAF 目录选择器）使用 Debug 包运行。Debug 与 `smoke` 变体的网络安全配置仅放行 `localhost` 和 `10.0.2.2` 的明文 HTTP。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
python3 tools/prepare-device-fixture.py --output fixtures/device
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

adb push fixtures/device /data/local/tmp/whisp-fixture
adb shell run-as app.whisp mkdir -p files/fixture
adb shell run-as app.whisp cp -r /data/local/tmp/whisp-fixture/. files/fixture/

adb shell am instrument -w \
  -e class app.whisp.PlaybackIntegrationTest \
  app.whisp.test/androidx.test.runner.AndroidJUnitRunner
```

## DLsite 实时探针

常规测试中默认跳过，手动排查线上协议变动时通过参数开启：

```sh
adb shell am instrument --user 0 -w \
  -e class app.whisp.DlsiteLiveIntegrationTest \
  -e probeRj "$WHISP_DLSITE_TEST_RJ" \
  -e probeDetails true \
  -e probeAsmr true \
  app.whisp.smoketest.test/androidx.test.runner.AndroidJUnitRunner
```

已购账号探针（`DlsiteAccountLiveIntegrationTest`）需先在 `app.whisp.smoketest` 登录页完成登录，再传入 `-e probeDlsiteAccount true`，结束后自动清理测试数据与会话。

## 基准测试与 Baseline Profile（`:benchmark`）

```sh
./gradlew :benchmark:connectedBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=app.whisp.benchmark.StartupBenchmark

./gradlew :benchmark:connectedBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=app.whisp.benchmark.BaselineProfileGenerator
```

## 提交前检查

```sh
./gradlew fmt
./gradlew qualityCheck
git diff --cached --check
```
