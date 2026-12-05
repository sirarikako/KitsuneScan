# KitsuneScan

Android 文档扫描、离线 AI 去手写及精准尺寸打印工具。

当前处于 V0.2 设计基线下的阶段 01 开发，尚未发布可用版本。界面遵循 Google Material Design 3；本地优先，外部 AI 仅在用户主动授权后使用。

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
当前工程具备扫描、图片/PDF 导入、文档浏览、非破坏性编辑及 Debug AI 模拟处理的基础实现，处于阶段 01 验收准备；真实 AI 和打印尚未实现。

授权分支推送或手动运行 Android 工作流，普通 CI 通过后自动进入固定签名与覆盖安装验收。日用优先下载通过验收的 Release，调试使用同次运行的 Debug。唯一需要配置的仓库 Secret 为 `KITSUNESCAN_TEST_KEYSTORE_BASE64`，密钥兼容及下载规则见[阶段 01 验收](docs/PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)。
