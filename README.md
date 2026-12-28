# KitsuneScan

仅供开发者本人使用的通用 Android 文档扫描、离线 AI 去手写及精准尺寸打印工具。不出售、不向他人提供、不公开发行或上架。App 不按文档内容、类型或实际用途限制功能及 AI 后端；实际使用仍须遵守适用第三方许可。详见 [开发约束](AGENTS.md)及[功能需求](docs/REQUIREMENTS.md)。

当前采用 V0.2 设计基线，具体实现及验收状态见[实施进度](docs/IMPLEMENTATION_PROGRESS.md)。界面遵循 Google Material Design 3；本地优先，外部 AI 仅在用户主动授权后使用。

## 设计资料
- [功能需求](docs/REQUIREMENTS.md)
- [UI 设计](docs/UI_DESIGN.md)
- [架构](docs/ARCHITECTURE.md)
- [图像流水线](docs/IMAGE_PIPELINE.md)
- [数据设计](docs/DATA_DESIGN.md)
- [打印设计](docs/PRINT_DESIGN.md)
- [模型管理](docs/MODEL_MANAGEMENT.md)
- [测试计划](docs/TEST_PLAN.md)
- [实施进度](docs/IMPLEMENTATION_PROGRESS.md)

## 开发
JDK 21、Android SDK 37（当前构建使用 37.1 minor platform）、Build Tools 37.0.0。
- `standard`（CPU/模拟器基线）CI 构建、单测及 lint 对应命令为 `./gradlew :app:assembleStandardDebug :app:assembleStandardRelease :app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebugAndroidTest`。`standardRelease` 默认开启 R8/资源压缩且仅打包 `arm64-v8a`（模拟器覆盖安装验证时传 `-PincludeX86_64Release=true`）。
- `qnn`（个人 ARM64 QNN HTP 构建）对应命令为 `./gradlew :app:assembleQnnDebug :app:assembleQnnRelease :app:testQnnDebugUnitTest :app:lintQnnDebug`。默认打包 HTP `V68/V69/V73/V75/V79`，排除 GPU 和旧 DSP 库。可用 `-PqnnHtpArchs=V73,V79` 指定子集，或用 `-PqnnHtpArchs=all` 保留完整 QNN 运行库（含 GPU 和旧 DSP）。
- 启动 API 36 模拟器或连接合适的专用测试机后，运行 `./gradlew :app:connectedStandardDebugAndroidTest` 执行普通仪器测试。普通 Debug 使用临时调试证书，避免在存有旧数据的日用设备上安装。
当前功能和真机验收状态以实施进度为准；Release 指供本人安装的构建类型，并非公开发行。

在 PR 合并前，`standard` 固定签名 APK 及 90 天保留的 R8 Mapping（`kitsunescan-release-mapping`）从授权开发分支的 Android Actions Artifact 下载；`qnn` 固定签名 APK 及独立保留的 R8 Mapping（`app-qnn-mapping-main-vc<versionCode>` 90 天 / `app-qnn-mapping-pr-<PR号>-vc<versionCode>` 30 天）仅推送至所有者私有仓库 `sirarikako/KitsuneScan.PrivateReleases`（绝不上传公开 Artifact）。日常安装验证优先使用 Release，调试使用同次运行的 Debug。分支授权、下载及 Retrace 用法见[阶段 01 验收](docs/PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)，版本选择和保留清理见[私有 APK 交付生命周期](docs/PRIVATE_RELEASE_LIFECYCLE.md)。

私有 QNN APK 按开放 PR 独立交付，PR 关闭/合并后自动清理，main 固定链接不变；对应 QNN R8 Mapping 按独立保留期留存以便回溯旧版崩溃。手动触发非 main 分支时，仅在可唯一关联同仓开放 PR 时上传；否则仅验证。详见 [私有 APK 交付生命周期](docs/PRIVATE_RELEASE_LIFECYCLE.md)。
