# 发布流程

## 版本号规范

- **候选版（RC）**：使用 `X.Y.Z-rc.N`（如 `0.5.0-rc.3`），Git 标签为 `vX.Y.Z-rc.N`。
- **正式版**：使用 `X.Y.Z`（如 `0.5.0`），Git 标签为 `vX.Y.Z`。
- **`versionCode` 单调递增**：每次构建新 RC 或正式版前递增 [app/build.gradle.kts](../app/build.gradle.kts) 中的 `versionCode`，保证可以直接覆盖安装。

## 本地签名配置

Release 构建默认生成未签名 APK。在仓库根目录创建 `.signing/signing.properties`（已被 `.gitignore` 与 `publicContentCheck` 排除，切勿提交）后，Gradle 会自动启用 `localRelease` 签名：

```properties
storeFile=whisp-release.jks
storePassword=<keystore-password>
keyAlias=<key-alias>
keyPassword=<key-password>
```

其中 `storeFile` 为相对 `.signing/` 目录的文件名。

## 发布步骤

### 1. 更新版本并验证

1. 在 `app/build.gradle.kts` 更新 `versionCode` 与 `versionName`。
2. 运行格式化与完整质量检查：

```sh
./gradlew fmt
./gradlew qualityCheck
```

3. 针对本次改动范围运行对应的设备集成测试（见 [docs/TESTING.md](TESTING.md)）。

### 2. 构建多架构与通用 APK

```sh
./gradlew -Pabis=arm64-v8a,x86_64 -PsplitApks :app:assembleRelease :app:lintRelease
```

检查 `app/build/outputs/apk/release/` 下的 3 个安装包，并用 `apksigner verify --print-certs <apk>` 核对签名证书指纹：

- `app-arm64-v8a-release.apk`
- `app-x86_64-release.apk`
- `app-universal-release.apk`

### 3. 生成 LGPL 配套源码与校验和

按 LGPL 分发要求生成配套源码归档（自动根据 `CMakeLists.txt` 校验并打包 `libnfs 8.0.1` 与 `libsmb2 7.0.0` 至 `third_party/`）：

```sh
python3 tools/package-release-source.py --version <version> --output-dir <release-dir>
sha256sum app/build/outputs/apk/release/*.apk <release-dir>/whisp-<version>-source.tar.gz > SHA256SUMS
```

### 4. 打标签与发布

- **RC 预发布**：创建 GitHub Pre-release 草稿并上传全部产物，验收通过后推送 `vX.Y.Z-rc.N` 标签并公开。
- **正式版**：将 `versionName` 改为 `X.Y.Z` 并递增 `versionCode`，重新执行上述检查、构建与源码打包后推送 `vX.Y.Z` 标签并发布正式 Release。

## 发布产物清单

| 产物 | 用途 |
| --- | --- |
| `arm64-v8a` / `x86_64` 分架构 APK | 体积更小，按设备架构选择安装 |
| `universal` 通用 APK | 包含全部 64 位 ABI |
| 配套源码归档（含 `third_party/libnfs/` 与 `third_party/libsmb2/`） | 满足 LGPL 源码分发与离线重建要求 |
| `SHA256SUMS` | 所有 APK 与源码归档的 SHA-256 校验清单 |
