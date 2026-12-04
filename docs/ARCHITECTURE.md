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

## 阶段 03 跨仓交付及主 App 集成契约

- ABI（双边）：Lib.Android 声明 AAR 与运行时依赖的实际 ABI/后端能力。生产 Release 及供真机安装的固定签名 Debug 仅打包 arm64-v8a；普通 CI Debug 保持 API 36 x86_64 instrumentation 可运行。优先使用已验证的 x86_64 CPU 制品进行引擎 smoke；若候选制品不支持 x86_64，必须延迟加载 Native 并在测试中显式注入 Mock 或报告不支持，不得启动崩溃或将 Mock 视为真实推理。区分构建变体/任务，不能用全局 ABI 过滤破坏模拟器或固定签名 APK。
- Maven（主仓消费）：当前 CPU 候选坐标 io.github.sirarikako.kitsunescan:restoration-android:<version>，registry https://maven.pkg.github.com/sirarikako/KitsuneScan.Lab.Android；以实际验收制品为准，在 settings.gradle.kts 集中配置并限制对应 group，版本固定。Lab.Android 负责发布和验证包访问授权，主仓 android.yml 与 fixed-debug-apk.yml 均需具备依赖读取能力：优先 packages: read 及经验证可跨仓访问的 GITHUB_TOKEN/GITHUB_ACTOR；不具备权限时使用最小权限的专用 classic PAT read:packages Secret 及匹配账号，并验证实际下载。用户级 ~/.gradle/gradle.properties 可配置 gpr.user/gpr.key 或使用环境变量；禁止凭据入仓/输出日志，禁止向不可信 PR 暴露 Secret。权限不足明确失败，不自动降级到其他制品或动态版本。
- 后端与许可（Lab.Android 发布、主仓最终审核）：CPU 候选可用于阶段 03 接口/业务联调，不代表 HTP 已交付或性能通过。正式目标仍是已验收的 QNN HTP 优先、自动明确 CPU 回退、手动 NPU 不静默回退。优先审核已验证版本的官方 Maven 依赖链（包括 QNN Runtime 实际制品内的独立授权、适用用途限制（尤其试卷处理场景）、适用 NOTICE 和最终 APK 分发条件），不将可下载或 ORT 的 MIT 声明等同于全部传递二进制授权。允许采用合规且经过验收的 QNN 制品，CPU/QNN ORT 不得重复解析或同时打包冲突实现；未授权组件和模型不得再分发，Lab 审核 AAR/POM/依赖，主仓复核实际解析的依赖、最终 APK 及分发条件。QNN 合规/实机性能尚未确认时记录未验收，不以 CPU 联调替代；若最终仅交付 CPU，须另行明确产品能力与性能是否接受，不擅自降低既有目标。
- 兼容基线及 Native 门禁（双边）：主仓当前 minSdk 36、compileSdk 37.1、targetSdk 37、AGP 9.5.3、Kotlin 2.4.21、JVM target 17、CI JDK 21，以实际 Gradle 配置为准。库允许不同构建工具链，但必须与主仓 Kotlin metadata、JVM target、AGP、SDK 和传递依赖兼容；需要升级主仓时先确认，不隐式改变工具链。Lab.Android 检查 AAR 与依赖宿主 ELF 的 16 KiB PT_LOAD 对齐，提供必要 consumer-rules.pro，并在启用 R8 的独立消费者验证 JNI/反射及真实合成推理；主仓在实际工具链构建 Debug/Release 并检查最终 APK 所有宿主 ELF、适用的 ZIP 16 KiB 对齐、Native 加载和依赖冲突。不以 pickFirst 掩盖未知 libc++_shared.so 冲突，不以未开启混淆的 assembleRelease 声称 R8 运行验证通过。QNN 特有 Native 路径/打包方式须经制品和设备验证；不为解决库缺陷擅自放宽主仓门禁。
- API（双边）：阶段 03 使用薄 LocalRestorationAdapter 把 App 的 RestorationEngine Flow 映射到 Lib.Android 的公开 API；阻塞推理在后台串行 worker 执行，进度回调不得重入或释放引擎。库负责单页阶段/分块进度、安全取消检查点、Session 复用/释放及实际执行元数据；主 App 负责任务/批量页进度、取消信号、停止后续页面、逐页持久化和中断恢复。取消不能承诺立即打断在途 Native/ORT 调用，安全结束后不得发布已取消的结果；不得从回调中关闭 Session。库正式结果须回到 L1 原尺寸及坐标（内部推理尺寸仅诊断），App 只校验、绑定几何版本及提交，不重复实现算法。库返回实际 backend/EP、整次回退与部分算子 CPU 混合执行、采样范围/不确定性、engineId/engineVersion/pipelineVersion/pipelineVariant、profileId/profileVersion 和 effectiveConfig；App 不把请求配置当作实际结果。阶段 03 改造 Coordinator 的逐次 release 行为并传递后台/内存压力等生命周期信号，120 秒空闲释放由库管理。
- 交付验收（双边）：Lab.Android 提供固定制品版本、来源提交及校验值、算法/配置版本、支持的各 Schema、ABI/依赖/许可证据、Android 真机品质/性能及连续运行/取消摘要；主仓实际消费固定 Maven 制品，验证现有业务、历史结果、模拟器及真实设备。在首次接入和每次升级 PR 的 IMPLEMENTATION_PROGRESS.md 记录版本、制品及报告链接、真实设备/系统/模型/配置/实际后端、性能与品质结果、CI 和未验收事项。不伪造实机结果，不要求其他实验仓库参与生成测试资源或成为正式交付门禁。
