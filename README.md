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
运行 `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`。
当前工程具备扫描、图片/PDF 导入、文档浏览、非破坏性编辑及 Debug AI 模拟处理的基础实现，处于阶段 01 验收准备；真实 AI 和打印尚未实现。

[阶段 01 验收清单及固定签名说明](docs/PHASE_01_ACCEPTANCE.md)
