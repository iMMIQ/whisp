# 原生依赖（libnfs、libsmb2 与 NEON DSP）

`:core:native` 模块负责编译 NFS、SMB 2/3 网络客户端以及 ARM64 NEON 音频 DSP 原生库。

## 上游源码与工具链

| 项目 | 固定版本 / Commit | SHA-256 | 许可证 |
| --- | --- | --- | --- |
| [sahlberg/libnfs](https://github.com/sahlberg/libnfs) | `8.0.1` (`504caa8c1c249da799b4a3bf88419f10b650e75b`) | `4372dfab0655d9ef2b68e7f3878e5284a133e7f5740d3c7a0bdba610619d6e1f` | LGPL-2.1-or-later / BSD |
| [sahlberg/libsmb2](https://github.com/sahlberg/libsmb2) | `7.0.0` (`62a861a043fadb69ee375464efb17e94099f8f76`) | `b5a55dd1597f1de81f927015cf4cb865fe58ea48d80a0a6006f74c94eb915e29` | LGPL-2.1-or-later |

| 构建项 | 值 |
| --- | --- |
| Android NDK / CMake | NDK `30.0.16248370` · CMake `3.31.6` |
| ABI | `arm64-v8a`、`x86_64`（默认构建 `arm64-v8a`） |
| C++ 运行时 | `-DANDROID_STL=none`、`-fno-exceptions -fno-rtti` |

源码拉取与校验在 [core/native/src/main/cpp/CMakeLists.txt](../core/native/src/main/cpp/CMakeLists.txt) 中由 CMake `FetchContent` 完成。

## 共享库拆分与约束

原生部分编译为 5 个共享库：

1. `libnfs.so`：上游 `libnfs 8.0.1`（关闭测试、工具、示例、文档、内部多线程与 TLS）。
2. `libsmb2.so`：上游 `libsmb2 7.0.0`（关闭 Kerberos / GSSAPI / 工具 / 示例，保留 NTLMSSP 与 SMB3 加密）。
3. `libwhisp_nfs.so`（[nfs_bridge.cpp](../core/native/src/main/cpp/nfs_bridge.cpp)）：向 `NfsNative` 提供只读目录遍历、`DirectByteBuffer` 与字节数组随机读接口。
4. `libwhisp_smb.so`（[smb_bridge.cpp](../core/native/src/main/cpp/smb_bridge.cpp)）：向 `SmbNative` 提供 SMB 2/3 只读遍历与随机读接口，凭据字节在使用后清零。
5. `libwhisp_dsp.so`（[dsp_bridge.cpp](../core/native/src/main/cpp/dsp_bridge.cpp)）：以 `-O3` 编译，为 `WhispAudioProcessor` 提供基于 `DirectByteBuffer` 与 ARM64 NEON 加速的声道互换、单声道合并与夜间柔化处理。

实现约束：
- SMB 与 NFS 仅执行只读挂载与只读打开，句柄与缓冲区在操作结束后显式释放。
- 路径以原始 UTF-8 字节数组跨 JNI 传递（拒绝含 NUL 字节或超长路径），文件长度与偏移统一使用 64 位整数以支持 > 4 GiB 文件。
- 编译开启 `-ffile-prefix-map`，将源码、构建目录与 NDK 路径统一映射为 `/whisp/source`、`/whisp/build`、`/android/ndk`。

## 离线源码重建

Release 附带的源码归档（由 `python3 tools/package-release-source.py --version <ver> --output-dir <dir>` 生成）已将上述固定版本的源码放在 `third_party/libnfs/` 与 `third_party/libsmb2/`。`:core:native` 会自动检测这两个目录（或通过 `-PlibnfsSourceDir` / `-Plibsmb2SourceDir` 显式传入）并离线构建：

```sh
./gradlew --offline -PsplitApks :app:assembleRelease

# 指定自定义路径
./gradlew --offline -PlibnfsSourceDir=/path/to/libnfs -Plibsmb2SourceDir=/path/to/libsmb2 :app:assembleRelease

# 直接使用 CMake 独立构建
cmake -S core/native/src/main/cpp -B build/native-offline \
  -DFETCHCONTENT_SOURCE_DIR_LIBNFS="$PWD/third_party/libnfs" \
  -DFETCHCONTENT_SOURCE_DIR_LIBSMB2="$PWD/third_party/libsmb2"
```

## 主机端测试与格式化

```sh
./gradlew nativeHostTest
./gradlew cppFormatCheck
./gradlew cppFormat
```

## 许可与分发要求

- `libnfs 8.0.1`：`LGPL-2.1-or-later` / BSD；`libsmb2 7.0.0`：`LGPL-2.1-or-later`。
- Whisp 原生桥接与 DSP 代码：`LGPL-3.0-or-later`（见 [LICENSE](../LICENSE) 与 [NOTICE](../NOTICE)）。
- 分发包含原生库的 APK 时，须同步提供包含上述固定版本上游源码的配套源码归档。
