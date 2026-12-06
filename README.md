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
- CI 构建、单测及 lint 对应命令为 `./gradlew :app:assembleDebug :app:assembleRelease :app:testDebugUnitTest :app:lintDebug :app:assembleDebugAndroidTest`。
- 启动 API 36 模拟器或连接合适的专用测试机后，运行 `./gradlew :app:connectedDebugAndroidTest` 执行普通仪器测试。普通 Debug 使用临时调试证书，避免在存有旧数据的日用设备上安装。
当前功能和真机验收状态以实施进度为准；Release 指供本人安装的构建类型，并非公开发行。

在 PR 合并前，可从授权开发分支的 Android Actions 运行下载通过固定签名及覆盖安装验证的 APK。日常安装验证优先使用 Release，调试使用同次运行的 Debug。分支授权和下载方式见[阶段 01 验收](docs/PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)。
