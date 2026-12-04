# 架构 V0.2

Kotlin + Jetpack Compose Material 3、ViewModel/StateFlow、Coroutines、Room、DataStore、SAF/Photo Picker、ML Kit BASE、PdfRenderer、Coil/区域渲染、OpenCV/C++、ORT/QNN/JNI、OkHttp、Android Print Framework、WorkManager、Keystore。minSdk 36 / targetSdk 37 / compileSdk 37 系列，生产 Native ABI arm64-v8a。当前工具链借鉴 KitsuneApp 已用配置，37.1 minor 平台仅为构建依赖兼容，需 CI 验证。

分层：UI -> application/domain -> repository/engine interfaces -> Android/Native。初期使用单 app Gradle module 下的逻辑包；共享 AI/Native 引擎明确隔离，后续作为版本化 Android Library/AAR，不依赖 UI。Lab 验证新引擎，主 App 固定已验收版本；唯一源码位置与交付方式待确认。

阶段 01 定义 RestorationEngine、不可变请求、事件、取消/释放、输出提交契约及仅测试用 Mock；阶段 03 接真实引擎。任务协调器持久化单页任务，串行推理，批量采用 mediaProcessing 前台服务，用户主动启动、通知进度、响应超时及取消。前台服务不保证永不被杀。逐页提交，启动识别中断并允许恢复。运行中的 Session 不释放；空闲超时初始 120 秒、后台空闲、模型切换或资源压力时安全释放。自动后端优先已验证 QNN，允许明确报告 CPU 回退；手动 NPU 不静默回退。实际 EP 必须记录。
