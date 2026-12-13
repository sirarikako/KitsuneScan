# 架构 V0.2

Kotlin + Jetpack Compose Material 3、ViewModel/StateFlow、Coroutines、Room、DataStore、SAF/Photo Picker、ML Kit 文档扫描（可配置模式，默认 FULL）、PdfRenderer、Coil/区域渲染、OpenCV/C++、ORT/QNN/JNI、OkHttp、Android Print Framework、WorkManager、Keystore。minSdk 36 / targetSdk 37 / compileSdk 37 系列，生产 Native ABI arm64-v8a。当前工具链借鉴 KitsuneApp 已用配置，37.1 minor 平台仅为构建依赖兼容，需 CI 验证。

分层：UI -> application/domain -> repository/engine interfaces -> Android/Native。初期使用单 app Gradle module 下的逻辑包；共享 AI/Native 引擎明确隔离，作为版本化 Android Library（`:engine-android`，主仓通过子模块挂载为 `:engine` 源码编译），不依赖 UI。唯一源码位置及两仓库职责见下文。

阶段 01 定义 RestorationEngine、不可变请求、事件、取消/释放、输出提交契约及仅测试用 Mock；阶段 03 接真实引擎。任务协调器持久化单页任务，串行推理，批量采用 mediaProcessing 前台服务，用户主动启动、通知进度、响应超时及取消。前台服务不保证永不被杀。逐页提交，启动识别中断并允许恢复。运行中的 Session 不释放；空闲超时初始 120 秒、后台空闲、模型切换或资源压力时安全释放。自动后端优先已验证 QNN，允许明确报告 CPU 回退；手动 NPU 不静默回退。实际 EP 必须记录。

## V0.2.1 本地 AI 引擎补充设计（阶段 03）

本补充不改变 V0.2 产品范围、优先级、正式 UI 或其他阶段设计。交付目标为开发者本人使用的 Android App，正式/生产表示经个人验收的内部基线，不表示对外发行；本设计的本地引擎开发、集成及验收仅涉及 KitsuneScan 与 KitsuneScan.Lab.Android 两个仓库，不依赖其他实验项目。

- KitsuneScan.Lab.Android 仓库持有 `:engine-android`（包名 `com.kitsunescan.restoration`）唯一引擎源码；Android Lab App 与 KitsuneScan 正式 App 共用此库。`:engine-android` 负责模型加载、配置解析、前处理、推理、Native 分块融合、后处理、输出网格还原及 Session 管理，并提供实际执行元数据和必要的性能采集、可选诊断接口。`:lab-tools` 与 Android Lab `:app` 负责实验调参、效果对比、连续稳定性测试、品质诊断 ZIP 组织及实验报告；实验 UI、诊断工具和报告组织不进入 `:engine-android`，正式 App 不挂载或依赖 `:lab-tools` 或 Lab `:app`。整理库时保留既有实验能力及已验证默认配置，不擅自调整算法或重做 Lab UI。
- 模型包/配置 Schema、算法语义、坐标规则、测试样本清单及品质评价规范由 KitsuneScan.Lab.Android 权威维护，正式 App 使用对应版本的契约。库版本独立于 App 版本；PipelineVersion 标识已冻结的算法规范，而非库实现版本。以 engineId、engineVersion、pipelineVersion 及必要的实验变体标识追溯；未遵循冻结规范的实验实现不得宣称通过该版本一致性验收。规范冻结、引擎开发和正式验收均可在上述两仓库内独立完成，不要求其他项目存在或同步更新。不新增 Lib.Core 或第三个引擎库/仓库。
- Android Lab `:app` 和主 App 共用 `:engine-android`，由 Lab 维护算子和坐标规范。主 App 通过 `external/engine` gitlink 固定完整提交 SHA，仅将 `external/engine/engine-android` 源码挂载为 `:engine`。第三方模型及 QNN SDK 等二进制的使用和分发遵循原有许可和私有交付规则。
- App 内 RestorationEngine 为业务适配契约；`:engine-android` 只接收原尺寸 L1 几何图像的输入/输出句柄及不可变配置，不依赖 Document/Page、Room、AssetStore 或 App 资产 ID。App 适配层负责解析资产、准备同坐标输入及 staging 输出、锁定几何版本、校验结果、提交事务和任务恢复。库返回结果、进度、取消/失败状态与实际执行元数据；保留现有 job/geometry/output 关联及防止过期覆盖的契约。阶段 03 扩展现有 Mock 请求/结果及协调器，不直接将 App 内部接口作为跨仓库 ABI。
- Session 由 `:engine-android` 管理，按模型身份/哈希及影响 Session 的后端、计算精度、运行选项等兼容键复用；仅改变不影响 Session 的前后处理配置不必重建。取消后安全结束；空闲超时初始 120 秒、后台空闲、模型切换、资源压力或不兼容配置变化时释放，运行中不得释放。App 提供任务取消及生命周期信号，不沿用阶段 01 Mock 每次 process 后立即 release 的行为。
- S18 保持自动/NPU/CPU；自动优先已验收 QNN HTP，允许明确报告 CPU 回退，手动 NPU 不静默回退。GPU 仅为未来 Lab 实验候选，不列入正式 Android 自动链路或 UI。记录实际 EP、整次回退与部分算子 CPU 执行情况（无法确认则标记未知），不误称混合执行为纯 NPU。
- 阶段 03 接入已验收的基础引擎并完成业务适配、持久化任务、结果比较及历史版本。自动区域保护功能仍为 P2；内部质量优化按 Lab 验收逐步引入，不新增业务入口，不以未成熟保护算法阻塞阶段 03。

## 阶段 03 跨仓交付及主 App 集成契约

- ABI（双边）：`:engine-android` 通过 `runtime` Product Flavor 隔离运行依赖与 ABI 能力：`standard` 支持 `arm64-v8a` 与 `x86_64`（保障主仓与 Lab 的 API 36 `x86_64` 模拟器仪器测试运行真实合成模型 smoke）；`qnnExperimental` 仅构建 `arm64-v8a`。生产 Release 及供真机安装的固定签名 Debug 由宿主 App 按构建类型/工作流收缩为仅打包 `arm64-v8a`，不在库层写死全局 ABI 过滤破坏模拟器或固定签名 APK。
- **算法实验型**用于模型、后端、算法、性能及画质优化。原则上先在 Lab 专项真机实验、验收及冻结 `engine-vX.Y.Z`，再接入主 App。
- **功能协作型**用于接口扩展、辅助输出与联合验收。同仓 Lab 功能 PR 的 `Android Lab P0` 自动直接检出并验证精确 PR head SHA，在同一次运行同一尝试内通过 Standard、QNN 与原生模拟器三项作业及 `Verify exact candidate checkout` 证明，并由 `pr-merge-compat` 校验与 Lab `main` 的合并兼容性（无需所有者手动触发 `workflow_dispatch`，`workflow_dispatch` 保留为备用方式）。主 App 开发分支与 PR 的 `Engine integration provenance` 校验固定 gitlink、Lab 源仓、同仓 Lab PR 关联、精确 checkout 证明及三作业结果；已通过验证的固定候选 SHA 只要仍属于该同仓 PR 提交历史，不因 PR 后续追加提交而无故失效。浮动引用、Fork 来源、仅有旧版合并预览构建及未经通过的候选被拒绝。通过后执行完整集成 CI，同仓可信触发在 `sign-and-verify`（含自动 Room Schema 跨版本覆盖验证）通过后交付固定签名 Standard 及所有者私有 QNN APK；QNN APK 仍在单 Job 内签名并直接推送至 `sirarikako/KitsuneScan.PrivateReleases`，继续隔离公开 Artifact。
- **正式合并**在主 App PR 的合并候选上运行独立的 `Formal engine for main`，覆盖纯文档 PR，需要 GitHub 分支规则将该检查设为必需。主 App `main` 构建也校验正式档案。gitlink 必须精确对应 Lab `main` 上的不可变注释 `engine-vX.Y.Z` tag，且 tag 内含 `docs/releases/<tag>.md`（非 Lab `main` 可达的 tag 明确报错拒绝）。功能协作型 Lab PR 真机验收通过后，以 **Merge commit** 合并到 Lab `main` 以保留实测候选 SHA，不采用 Squash/Rebase 改写该 SHA。正式档案记录已测试的候选 SHA，冻结提交的引擎代码、Native、R8 配置和依赖构建输入须与实测版本一致。仅接受引擎 Gradle 中 `engineVersion` 默认版本字符串的变更及引擎构建输入范围外的验收档案和文档同步。影响运行行为的变更须在新候选上重新验收。现有 `engine-v1.0.0-rc1` 保留原个人基线档案。
- 后端与许可（Lab.Android 维护、主仓最终审核）：`standard`（CPU ORT）用于接口/业务联调及模拟器 CI，不代表 HTP 已交付或性能通过。个人使用目标仍为已验证 QNN HTP 优先、自动明确 CPU 回退、手动 NPU 不静默回退。后端选择以实际构建、设备、模型兼容性、执行验证和用户选择为依据，不依据文档内容、类型或实际用途。审查实际制品、官方获取渠道、个人使用范围、适用许可及 NOTICE，不将 ORT MIT 或通用工具定位视为许可豁免；POM 与包内许可冲突及实际使用疑问独立记录。无公开分发需求，不以公众发行及下游许可审批阻塞许可允许的开发和基准验证。QNN 个人构建须符合适用许可、仅本人可访问；禁止未经授权的公开产物。CPU/QNN ORT 不得重复解析或同时打包冲突实现；`standard` 默认构建与模拟器门禁保持不变，`qnn` 个人构建走私有 Release 交付，真机 HTP 性能与画质仍须独立实测验收。
- 兼容基线及 Native 门禁（双边）：Lab 构建工具链对齐主仓（Gradle 9.9.2、AGP 9.5.3 内置 Kotlin、Kotlin 2.4.21、compileSdk 37.1、JVM target 17、CI JDK 21，以实际 Gradle 配置为准；`:engine-android` `minSdk` 保持 33 以兼顾实验设备并满足主仓 `minSdk 36` 合并要求；子模块不硬编码插件版本）。`:engine-android` 提供必要 `consumer-rules.pro`；由 Lab Release/R8 测试与主仓真实集成构建（Debug/Release）直接验证 JNI/反射、真实合成推理以及全部宿主 ELF 的 16 KiB `PT_LOAD` 对齐、适用 ZIP 16 KiB 对齐、Native 加载和依赖冲突。不以 `pickFirst` 掩盖未知 `libc++_shared.so` 冲突，不以未开启混淆的 `assembleRelease` 声称 R8 运行验证通过。QNN 特有 Native 路径/打包方式须经实际变体和设备验证；不为解决库缺陷擅自放宽主仓门禁。
- API（双边）：阶段 03 使用薄 LocalRestorationAdapter 把 App 的 RestorationEngine Flow 映射到 `:engine-android` 的公开 API；阻塞推理在后台串行 worker 执行，进度回调不得重入或释放引擎。库负责单页阶段/分块进度、安全取消检查点、Session 复用/释放及实际执行元数据；主 App 负责任务/批量页进度、取消信号、停止后续页面、逐页持久化和中断恢复。取消不能承诺立即打断在途 Native/ORT 调用，安全结束后不得发布已取消的结果；不得从回调中关闭 Session。库正式结果须通过 `OutputGrid.restoreToInput` 无条件回到 L1 原尺寸及坐标（内部推理尺寸仅通过 `@ExperimentalRestorationApi` 诊断接口提供），App 只校验、绑定几何版本及提交，不重复实现算法。库返回实际 backend/EP、整次回退与部分算子 CPU 混合执行、采样范围/不确定性、engineId/engineVersion/pipelineVersion/pipelineVariant、profileId/profileVersion 和 effectiveConfig；App 不把请求配置当作实际结果。阶段 03 改造 Coordinator 的逐次 release 行为并传递后台/内存压力等生命周期信号，120 秒空闲释放由库管理。
- 整页推理使用正式 PreprocessingOptions，Lab 维护分析和所有算子。一次性 restore 按实际结果输出 KBR1、无损 RGB 参照或仅使用几何 L1。见[局部修整流水线](IMAGE_PIPELINE.md#核心功能补完局部修整)。
- 交付验收可使用主 App 或 Lab App 的真实 Android 设备结果。根据影响范围选择画质、延迟、PSS、连续使用、取消和历史数据等项目，在档案中注明设备、后端、App 版本、适用范围、实际结果和未覆盖项。性能专项确有比较需求时再安排十轮量化。功能协作先用签名候选验收，再由所有者确认以 Merge commit 合并 Lab 功能 PR 并冻结 tag，最后由主 App PR 更新正式 gitlink 并重新验证。[Lab 引擎交付契约](https://github.com/sirarikako/KitsuneScan.Lab.Android/blob/main/docs/ENGINE_DELIVERY.md#跨仓开发与验收)


### GitHub 门禁设置

- KitsuneScan 的 `main` 应配置：禁止删除与非快进更新、要求通过 PR 合并（单人仓库无需额外审批人以免自锁）、要求合并分支基于最新 `main`、要求通过 GitHub Actions 的 `Formal engine for main`。带 Android 变更的 PR 还应核对完整 `Android` 流水线结果（现有 `android.yml` 按路径触发，纯文档 PR 由 `Formal engine for main` 覆盖）。
- Lab 的 `main` 应配置：禁止删除与非快进更新、要求通过 PR 合并（单人仓库无需额外审批人）、要求合并分支基于最新 `main`、要求通过 `Android Lab P0` 全部 4 项检查（`android (standard, Standard)`、`android (qnnExperimental, QnnExperimental)`、`android-native-smoke`、`pr-merge-compat`）；同时为 `refs/tags/engine-v*` 配置禁止更新与删除的 tag 保护规则。新 tag 创建由所有者在实际验收后授权。实际是否已生效以仓库实时 Ruleset 状态为准。

## 单页编辑会话与预览

`DocumentScreen` 继续分配独立页面会话 ID，`EditorScreen` 只订阅匹配该页的状态。一个 `EditorViewModel` 接收事件，协调以下对象，只有 `EditorSession` 持有可写状态流。页面子协程随会话替换取消。已经交给 Room 的写入以数据库实际结果为准，不能靠取消协程撤回。

| 职责 | 原实现 | 当前边界 |
|---|---|---|
| 会话和路由 | 页面按 nullable 工具对象分派，另有路由和运行标记 | `EditorWorkspace` 表示模式、对象、覆盖层和返回目标。`EditorState` 校验唯一工具负载及候选身份，处理进度与覆盖层同步。面板按钮仅传递意图 |
| 草稿及历史 | 每个写入点分别维护两个栈并触发刷新 | `EditorTransactionController` 串行接收写入，交给现有 Repository 校验 token、generation、基线和工作版本。先发布写入与撤销结果，再刷新画面。S14 继续独立读不可变快照 |
| 预览 | 各画布重复请求图层，临时结果和稳定画面散落在 VM 与 Compose | `EditorPreviewController` 管理已发布画面、瞬态请求及按像素复用。画布只管理当前要显示的分辨率、几何和帧交接 |
| AI | 笔迹、候选、预览状态及清理分离 | `EditorRestorationController` 处理推理、取消及候选。每个 `CandidateSession` 持有输入和结果、租约、笔迹、内容版本及请求代次。仅当前请求对象可发布，重试不增加内容版本 |
| 界面 | 页面集中绘制工具及比较页，工具自行选接消息 | `DraftWorkspace`、参数面板、AI 弹窗、`CompareScreen` 与既有 S06、S36 组件分别展示。宿主统一在实测底栏及导航栏上方显示消息，按会话消费一次 |

- S05 进入 S06 前准备完整 L0，准备可取消。临时变换与工具内撤销保存在 `GeometrySession`。S36 绑定草稿或明确候选 ID，完成笔迹与撤销记录由 `BrushSession` 管理。仅当前画布已呈现的完整笔迹允许提交，普通修整整体产生一次主撤销。动画不触发写库。
- 调整与滤镜各次进入建立独立的 `ParameterEditSession`，绑定原草稿、完整 L4 与手势值。`ToolHistory` 只存不可变参数，每次手势结束、重置或实际切换形成一步。返回按完整值比较，有效时写一次草稿。页面级栈切换完整 revision，只有成功写入新内容才清空重做。写前失败保留会话，已写后失败只重试预览。
- 同一工作版本可有多个渲染输入。普通预览按请求代次和当前参数发布，拖动、普通和原生规格独立缓存。放大画面按完整 PreviewPixels 匹配。缩略图使用各自的滤镜值。
- S36 返回等待当前展示者显示完整笔迹，超时或失败提供重试、放弃和继续编辑。候选级历史仅记录每次修整后的笔迹序列，撤销和重做递增内容版本并重绘，无须推理。重试只递增请求代次，放弃和重新处理释放整个候选。S13 应用使用 applyRestorationCandidate，S05 保存才调用 commitDraft。
- S11 → 处理覆盖层 → S13。取消或处理失败回到 S11，在弹窗内显示本次反馈并保留具体失败原因。S11 与工作区、S14 的消息在进入可见区域后按事件身份确认，重建页面不重播，重试清除上次提示。候选 S36 返回 S13，只重绘该候选。应用时复核原草稿及几何，冲突时放弃过期候选并重读草稿，其他写入失败可继续比较和重试。放弃不写草稿。
- S14 的列表与详情按页面生命周期读取。删除意图交给页面会话串行写入，Room 在同一事务校验草稿和版本保护条件。成功后清除两个栈里的全部引用并推进列表刷新代次，不产生草稿或撤销步骤。退出 S14 仍会完成同步，替换页面则隔离旧任务。
- Activity 重建复用 VM。进程重建从 Room 恢复已写草稿，未提交的工具编辑、候选和各级历史栈不跨进程。只保存轻量导航、视口及既有自动弹窗选择。工作区画面交接仍由 `WorkspaceVisit`、`WorkspaceFrame`、`CropHandoff` 和既有显示矩阵负责。

### 像素复用与所有权

请求发布校验页面会话、工作 revision、候选或工具身份及任务有效性。缓存命中另按输入判定，包含原资产、PDF 页、源尺寸、采样规格、几何网格与变换、输出资产、参考图、白底、历史矩形、笔迹、调整、候选及修改版本。物理尺寸变更可复用相同像素。L0 不依赖编辑图层。L1 去掉恢复、遮罩和调整。L3 保留遮罩但不含 L4。S36 可借用 S05 的最终图作显示，带调整时仍单独准备未调整的计算底图。S13 高清与 S36 高清可复用相同输入的 L1 与结果图。临时调整、笔刷增量块、历史图及有租约的比较双图不进入工作区缓存。

单会话缓存最多 12 项，强引用合计不超过 24 MiB 与应用最大堆八分之一中较小者。单图超限只保留弱引用。此限额不含当前显示、渲染工作区、候选租约和过渡帧。缓存只接收渲染器新建的只读图，过期且未借出的结果立即回收。已经发布的图由缓存、画布和过渡帧共享，淘汰只断开引用，最后一位读者退出后由系统回收。切页、结束、内存提醒时清缓存，替换或丢弃候选时清对应项。比较图继续由租约在退役且最后一次借用结束后释放。

## 编辑器局部修整

S31 已废止。S14 历史版本独立打开。工作区用 S11/S12 覆盖层处理整页 AI 请求，S13 持有候选对象，只有 S36 编辑 L3。S36 关闭时返回进入前的草稿或候选比较视口。返回草稿时一次有效修整产生一个可撤销版本，保留原有矩形。新候选只累积本次笔迹，确认 S13 才随 AI 结果写入草稿。

候选更新或失败期间禁止应用。重试用最新笔迹重绘，沿用会话、页面、几何、工作版本、候选 ID 和预览请求代次校验。丢弃时取消任务并释放过期结果，已显示的比较图等待最后一个绘制租约释放。

## 外部文档与普通导入

系统文档只接受具备读取授权的外部 content URI。无界面的接收 Activity 保持临时读取授权并唤回已有 App 任务。它与 MainActivity 共用进程级接收队列。MainActivity 保持 singleTop，在已恢复前台且可安全导航时串行执行现有 ImportCoordinator。已有编辑会话负责保存、放弃和草稿恢复。导航空闲时先处理明确点击的批处理通知，再消费队首可运行的分享。异常请求暂停并让出队首，用户重试时排到可运行队尾。后台批处理继续受现有 AI 并发约束。

导入返回本次新增的页面 ID，所有正常入口共享单页和批量 S11 路由。所有导入来源均以设置中的 ProcessingChoice 初始化自动弹窗，编辑会话或批量面板持有本次选择，手动打开 S11 才能写入全局记忆。推理继续由用户确认启动。

## 预处理与通用局部修整

预览像素身份含几何来源、两类参照 ID、白底及含填色的笔迹。发布仍校验会话和工作版本。编辑器借用原图对照作为 L1，正式渲染在覆盖前读取 L1，禁止在渲染锁内重入。S13 确认前只改候选，S36 普通应用沿用单次草稿事务。

## 页面导航宿主与正式缩略图缓存

- 职责分离：`DocumentScreen` 负责业务状态、扫描导入、外部分享与任务协调；`DocumentNavigationHost` 通过单一 keyed slot 循环保留页面从 `active → outgoing` 转换期间的 Composition 身份与已加载封面，并对离场编辑器使用只读 `EditorExitBackdrop`（不重新挂载已关闭 `EditorScreen` 或重复 `SaveableStateProvider`）；快速反向从上一帧实际位移/透明度续播；`EditorWorkspaceHost` 继续专职编辑工作区内部模式切换；`DocumentHomeScreen` 与 `DocumentDetailScreen` 通过 `DocumentScrollRegistry` 与 `DocumentCoverRegistry` 保留滚动位置、已确认封面与页数（区分未加载与确认空文档，随文档删除清理）。
- `PageThumbnailCache`（由 `ScanData` 持有并注册 `ComponentCallbacks2`）独立于 `WorkspacePreviewCache`，仅缓存已提交正式版本的 `pageId + revisionId + RenderSpec` 缩略图，按实际字节数 LRU 限制（默认 `min(24 MiB, maxHeap / 8)`），并对版本索引设上限裁剪；通过不可分割的 `ThumbnailVisual` 将 Bitmap 与其真实渲染版本及 `confirmed` 状态绑定，新版本加载失败时显式展示失败态而非持续用旧图冒充；保存退出时仅通过 `putFormalDownscaled` 将完整正式结果缩放到目标 512px 规格写入缓存。
- `BatchUiSnapshotCache` 缓存 S12 最近有效任务与逐页快照供后台恢复首帧复用，实时 Room 订阅仍为权威来源，拒绝过期时间戳与跨任务污染；S12 关闭前仅对可见及相邻已完成页做有界（220ms）缩略图预热。
- `ThumbnailBoundsRegistry`（按 `layoutEpoch` 校验返回后真实坐标）与 `SharedImageTransitionController` 采用显式阶段机（`WAITING_FOR_TARGET_LAYOUT → FLYING → WAITING_FOR_TARGET_READY → HANDED_OFF / DEGRADED`）：不猜测屏幕百分比目标矩形，动画结束后在目标就绪前保持合法图像（有界等待），仅在版本与几何比例兼容时原位升级为 1440px；外层共享覆盖隐藏仅作用于 `Canvas` 呈现层 `graphicsLayer`，绝不捕获进 `WorkspaceFrame` 绘制闭包以彻底隔离内外动画。
- S13 应用候选时，`EditorTransactionController.applyCandidate` 将数据库提交后的真实目标快照校验回调 `onApplied(persistedSnapshot)` 与 `clearCandidate()` 严格分离：仅在 Room 接受写入且像素输入完全匹配时晋升候选高清缓存，冲突（`EditConflictException`）、放弃或像素不匹配绝不晋升，缓存提升失败不影响 `COMMITTED` 事务语义。

