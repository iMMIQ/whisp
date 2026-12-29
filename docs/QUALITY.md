# 构建与质量检查

## 本地工具准备

项目固定工具版本（Android / Kotlin 依赖见 [gradle/libs.versions.toml](../gradle/libs.versions.toml)）：

- **JDK**：21
- **Gradle Wrapper**：9.9.4（`./gradlew`）
- **Android SDK**：`platforms;android-37.2`、`build-tools;37.0.0`、`ndk;30.0.16248370`、`cmake;3.31.6`
- **Kotlin / Gradle 格式化**：Spotless 8.12.0 + ktfmt 0.65
- **Python 格式化**：Black `26.10.1`
- **C++ 格式化**：`clang-format-19`（配置见 [.clang-format](../.clang-format)）

Debian / Ubuntu 环境准备：

```sh
sudo apt-get install -y openjdk-21-jdk-headless python3-venv clang-format-19 cmake g++ ccache
python3 -m venv .venv
.venv/bin/python -m pip install black==26.10.1
export WHISP_BLACK="$PWD/.venv/bin/black"
```

如果 `clang-format-19` 不在默认 `PATH` 中，可通过 `WHISP_CLANG_FORMAT` 指定路径。

## 格式化与 `qualityCheck`

```sh
./gradlew fmt
./gradlew qualityCheck
```

`qualityCheck` 包含的子任务：

| 任务 | 作用 |
| --- | --- |
| `spotlessCheck` | 检查 Kotlin、Gradle 脚本、Markdown、属性文件、ProGuard 规则和版本目录格式 |
| `pythonFormatCheck` | `black --required-version 26.10.1 --check tools` |
| `publicContentCheck` | 执行 `python3 tools/check-public-content.py` 扫描敏感信息与禁止入库文件 |
| `cppFormatCheck` | `clang-format-19 --dry-run --Werror` 检查 `core/native/src/main/cpp/` |
| `nativeHostTest` | 主机端编译并运行 C++ JNI 桥接测试（ASan + UBSan） |
| `:core:model:testDebugUnitTest` | `:core:model` 单元测试 |
| `:app:testDebugUnitTest` | `:app` JVM 单元测试（离线 Robolectric） |
| `:app:lintDebug` / `:app:lintRelease` | `:app` Debug / Release Lint（`warningsAsErrors`） |
| `:core:model:lintRelease` / `:core:native:lintRelease` | 子模块 Release Lint |
| `:benchmark:compileBenchmarkKotlin` | 检查 `:benchmark` 编译 |

## 公开内容检查

[tools/check-public-content.py](../tools/check-public-content.py) 同时检查工作区与暂存区（staged blobs），拦截：

- 本机个人目录与挂载路径（示例 URL 中的路径段除外）
- 私有内网 IPv4 / IPv6 地址（放行 `127.0.0.1` 与 `10.0.2.2`）
- 私钥 PEM、常见访问令牌、字面签名密码字段
- 禁止入库的目录与二进制扩展名（`.signing/`、`fixtures/`、`artifacts/`、`local.properties`、`.env*`、密钥库、APK、音视频与数据库文件等，两个固定 SHA-256 的合成测试视频除外）

## 构建加速

- [gradle.properties](../gradle.properties) 默认启用并行构建、Build Cache 与 Configuration Cache。
- 设置 `WHISP_SMB_TEST_CONFIG` 运行真实 Samba 测试时，Gradle 会自动关闭该任务缓存。
- Robolectric 预插桩 Android SDK 通过 Gradle `robolectricSdk` 配置解析（[settings.gradle.kts](../settings.gradle.kts) 优先走 Google Maven Central 镜像），测试运行时启用 `-Drobolectric.offline=true`。
- 日常开发可通过 `-Pabis` 裁剪架构，并启用 `-Pccache` 缓存原生 C/C++ 编译对象：

```sh
./gradlew -Pccache -Pabis=arm64-v8a :app:assembleDebug
./gradlew -Pccache -Pabis=x86_64 -PsmokeTest :app:assembleSmoke :app:assembleSmokeAndroidTest
```

如需分析构建耗时，可附加 `--profile` 在 `build/reports/profile/` 生成报告。

## CI 流水线

GitHub Actions 配置在 [.github/workflows/quality.yml](../.github/workflows/quality.yml)，在 `main` 推送、PR 及手动触发时执行：

1. 在 `ubuntu-24.04` 安装 JDK 21、Python 3.12、`black==26.10.1`、`clang-format-19`、`ccache`、`cmake`、`g++` 与固定版本 Android SDK / NDK，并恢复 Gradle 与 `ccache` 缓存。
2. 以 `-Pccache -Pabis=x86_64` 运行 `qualityCheck`、`:app:assembleDebugAndroidTest`、`:benchmark:assembleBenchmark`，再以 `-PsmokeTest` 验证 `:app:assembleSmoke` 与 `:app:assembleSmokeAndroidTest`。
3. 运行 `-Pccache -PsplitApks :app:assembleRelease` 验证 64 位分架构与通用 Release APK 构建及 R8 混淆；失败时上传测试与 Lint 报告。
4. `main` 分支构建成功且原 `ccache` 未命中时写回缓存。

## 编译器设置

- Kotlin 启用 `allWarningsAsErrors = true`，C++ 原生桥接启用 `-Wall -Wextra -Werror`。
- SDK 范围为 `compileSdk = 37.2`、`targetSdk = 36`、`minSdk = 28`。
- Material 3 由 Compose BOM 管理至 `1.5.0`，共享元素转场使用的实验 API 由设备端 UI 测试覆盖。
