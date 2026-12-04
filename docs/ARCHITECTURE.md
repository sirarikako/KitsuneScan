# 架构 V0.2

Kotlin + Jetpack Compose Material 3、ViewModel/StateFlow、Coroutines、Room、DataStore、SAF/Photo Picker、ML Kit BASE、PdfRenderer、Coil/区域渲染、OpenCV/C++、ORT/QNN/JNI、OkHttp、Android Print Framework、WorkManager、Keystore。minSdk 36 / targetSdk 37 / compileSdk 37 系列，生产 Native ABI arm64-v8a。当前工具链借鉴 KitsuneApp 已用配置，37.1 minor 平台仅为构建依赖兼容，需 CI 验证。

分层：UI -> application/domain -> repository/engine interfaces -> Android/Native。初期使用单 app Gradle module 下的逻辑包；共享 AI/Native 引擎明确隔离，采用版本化 Android Library/AAR，不依赖 UI。唯一源码位置及两仓库职责见下文。

阶段 01 定义 RestorationEngine、不可变请求、事件、取消/释放、输出提交契约及仅测试用 Mock；阶段 03 接真实引擎。任务协调器持久化单页任务，串行推理，批量采用 mediaProcessing 前台服务，用户主动启动、通知进度、响应超时及取消。前台服务不保证永不被杀。逐页提交，启动识别中断并允许恢复。运行中的 Session 不释放；空闲超时初始 120 秒、后台空闲、模型切换或资源压力时安全释放。自动后端优先已验证 QNN，允许明确报告 CPU 回退；手动 NPU 不静默回退。实际 EP 必须记录。

## V0.2.1 本地 AI 引擎补充设计（阶段 03）

本补充不改变 V0.2 产品范围、优先级、正式 UI 或其他阶段设计。正式交付目标为 Android；本设计的本地引擎开发、集成及验收仅涉及 KitsuneScan 与 KitsuneScan.Lab.Android 两个仓库，不依赖其他实验项目。

- KitsuneScan.Lab.Android 仓库持有 Lib.Android 唯一引擎源码；Android Lab App 与 KitsuneScan 正式 App 共用此库。Lib.Android 负责模型加载、配置解析、前处理、推理、Native 分块融合、后处理及 Session 管理，并提供实际执行元数据和必要的性能采集、可选诊断接口。Android Lab App 负责实验调参、效果对比、连续稳定性测试、品质诊断 ZIP 组织及实验报告；实验 UI、报告组织不进入库，正式 App 不依赖 Lab App 或其诊断工具。整理库时保留既有实验能力及已验证默认配置，不擅自调整算法或重做 Lab UI。
- 模型包/配置 Schema、算法语义、坐标规则、测试样本清单及品质评价规范由 KitsuneScan.Lab.Android 权威维护，正式 App 使用对应版本的契约。库版本独立于 App 版本；PipelineVersion 标识已冻结的算法规范，而非库实现版本。以 engineId、engineVersion、pipelineVersion 及必要的实验变体标识追溯；未遵循冻结规范的实验实现不得宣称通过该版本一致性验收。规范冻结、引擎开发和正式验收均可在上述两仓库内独立完成，不要求其他项目存在或同步更新。不新增 Lib.Core 或第三个引擎库/仓库。
- AGENTS.md 的 Lab 与主 App 不重复维护算法约束针对 Android Lab 与正式 App 共用 Lib.Android；正式引擎须通过 Android 实机验收。具体算法规范由 KitsuneScan.Lab.Android 统一维护并冻结版本，主 App 引用规范版本，不重复维护算子公式。Android Lab App 通过本仓库 Gradle project dependency 直接依赖 Lib.Android；正式 App 通过固定 Maven 版本消费已验收的 Android Library/AAR，优先采用 GitHub Packages 交付，不跟随 Lab 分支浮动，不复制引擎算法。交付须固定版本、来源提交及制品校验值，CI 可重复获取并构建；正式发布由显式授权的手动工作流执行，日常实验 CI 不消耗正式引擎版本号，已发布版本不得覆盖，主 App 通过明确升级依赖版本更新。Maven 坐标、访问权限和实际发布工作流在阶段 03 按仓库权限及许可确认；MavenLocal 仅可用于本地联调，不作为 CI 唯一制品来源。未经确认再分发授权的模型、QNN SDK 等二进制不得进入仓库、AAR、APK、Release 或下载清单；许可不明确的依赖须先解决合法构建/交付途径。
- App 内 RestorationEngine 为业务适配契约；Lib.Android 只接收原尺寸 L1 几何图像的输入/输出句柄及不可变配置，不依赖 Document/Page、Room、AssetStore 或 App 资产 ID。App 适配层负责解析资产、准备同坐标输入及 staging 输出、锁定几何版本、校验结果、提交事务和任务恢复。库返回结果、进度、取消/失败状态与实际执行元数据；保留现有 job/geometry/output 关联及防止过期覆盖的契约。阶段 03 扩展现有 Mock 请求/结果及协调器，不直接将 App 内部接口作为跨仓库 ABI。
- Session 由 Lib.Android 管理，按模型身份/哈希及影响 Session 的后端、计算精度、运行选项等兼容键复用；仅改变不影响 Session 的前后处理配置不必重建。取消后安全结束；空闲超时初始 120 秒、后台空闲、模型切换、资源压力或不兼容配置变化时释放，运行中不得释放。App 提供任务取消及生命周期信号，不沿用阶段 01 Mock 每次 process 后立即 release 的行为。
- S18 保持自动/NPU/CPU；自动优先已验收 QNN HTP，允许明确报告 CPU 回退，手动 NPU 不静默回退。GPU 仅为未来 Lab 实验候选，不列入正式 Android 自动链路或 UI。记录实际 EP、整次回退与部分算子 CPU 执行情况（无法确认则标记未知），不误称混合执行为纯 NPU。
- 阶段 03 接入已验收的基础引擎并完成业务适配、持久化任务、比较/矩形恢复等原范围。自动区域保护功能仍为 P2；内部质量优化按 Lab 验收逐步引入，不新增业务入口，不以未成熟保护算法阻塞阶段 03。
