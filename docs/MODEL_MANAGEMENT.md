# 模型及外部 AI V0.2

P0 手动导入模型包（ONNX+配置；许可信息如实记录），验证 SHA256、版本、输入输出、配置及兼容性。多模型共存、选择默认、查看信息、删除；不做复杂同模型版本切换 UI。导入先验证再切换，失败保留旧模型；删除不影响已生成的复原图片。模型包配置包括 schemaVersion、ID/version/hash、task/format/precision、Tensor 定义、预处理、tile/halo/blend、后端/计算精度/线程、来源及授权。

STRnet2/STRAIDR 权重、转换及个人使用条件须独立核查；默认由本人从合法来源获取并手动导入。未经授权不提交源码、向他人提供模型或上传含模型的公开 APK/Artifact；不建设公开模型分发平台。本人可用的官方来源下载及本地集成仅在适用许可允许时考虑。

P1 外部 AI Provider（百度优先、腾讯待验证），手机直连 HTTPS，无中转服务器。用户主动授权上传范围及潜在费用，凭据由 Keystore 支持的加密方式保存，不写日志/备份；记录调用次数，不冒充真实费用或余额；不自动重试可能重复计费的请求。检查返回图片几何对齐。

## V0.2.1 模型与执行配置

模型包仍可附带推荐预处理和运行参数，但这些推荐值不等同模型固有约束，不需要因算法更新而重新导入相同权重。

| 对象 | 职责 |
| --- | --- |
| ModelPackage | schemaVersion、ID/version/hash、task、格式/权重精度、Tensor、输入输出约束、来源/许可、能力声明及可选推荐值；固有约束不可由高级设置覆盖 |
| ProcessingProfile | 可独立版本化的前后处理策略（放大、插值、二值化、OpenCV、保护等），包含 profileId、profileVersion 及自身 schemaVersion，区分已验收配置和实验候选 |
| RuntimeConfig | 后端、计算精度、线程、tile/halo/blend、影响 Session 的运行选项；须满足模型/设备/流水线约束 |
| PipelineVersion | KitsuneScan.Lab.Android 已冻结的算法规范版本（前处理、推理组织、后处理及算子语义）；随引擎交付，不由用户任意设置，也不是库实现版本 |

允许覆盖的参数由低到高：引擎基础默认值 -> 模型推荐值 -> 选定的已验收 ProcessingProfile（及对应 Android 运行默认值） -> 用户允许的高级覆盖 -> 运行时解析和兼容性校验。模型固有约束、能力与资源限制始终生效；不兼容的明确选择不得静默改成别的算法或后端。自动策略可在已声明的兼容范围内解析/回退，并记录原因及实际生效值。任务冻结请求和模型身份，运行后返回不可变的 EffectiveConfig，不受设置中途修改影响。

能力声明保持轻量、可版本化：输入色彩空间/通道、固定或动态尺寸、Tensor 类型、必需前处理、复原图/遮罩/分数图等输出及可选辅助输出、已验证后端/精度。配置校验区分模型声明和设备实际可用性；缺少能力时明确拒绝不兼容配置或标记可用的已验收替代策略，不假设所有模型提供分数图。

ModelPackage、ProcessingProfile、RuntimeConfig 的 Schema、参数语义和兼容规则由 KitsuneScan.Lab.Android 权威维护并版本化，Android Lab 与正式 App 使用同一套解析契约。模型包的推荐运行参数允许按平台分区，正式 Android 引擎只解析 runtimeProfiles.android；缺少时使用 Android 已验证的兼容默认值，不能保证兼容则拒绝运行，禁止借用其他平台分区。其他平台分区不是必需项，也不属于正式 App 的开发或验收范围。最终参数仍须按上述优先级校验并记录实际生效值。

engineId 标识引擎实现（如 android），engineVersion 标识独立的 `:engine-android` 版本（候选对应固定提交，正式交付对应固定 `engine-vX.Y.Z` tag），pipelineVersion 标识冻结规范；尚未符合冻结规范的新算法只能记录基础规范版本及非空 pipelineVariant（实验变体），不得冒称标准实现；无适用冻结规范时 pipelineVersion 可为空并标记实验态。正式 Android 交付须通过对应规范及 Android 实机验收；库及规范独立于其他实验项目演进。模型/配置导入校验失败保留旧模型，不因引擎升级自动修改历史复原结果；新模型或配置需要兼容验证。模型及 SDK/运行时的实际使用与分发许可同样适用于 `:engine-android` 与主仓集成产物；内部个人交付不等于公开发行。

S11 单页/批量保留本次选择，直接打开 S18 去手写或 S19 模型管理。设置首页「AI 引擎与模型」显示默认模型并进入 S19，后端独立选择；引擎诊断单独显示缓存状态，手动释放须在空闲时由推理工作线程处理并验证结果。模型详情直接列出技术信息；删除时检查活动任务。切换默认模型沿用原生命周期回调，已创建任务使用冻结参数。引擎恢复不重置模型、去手写参数或备用预设。实验参数仍留在 Lab/Debug，不增加空菜单。

## 版本命名及引擎兼容

- engineVersion 为 `:engine-android` 实现版本（候选对应固定提交，正式交付对应固定 `engine-vX.Y.Z` tag）；pipelineVersion 为冻结算法语义版本，pipelineVariant 标识未冻结的实验变体；modelVersion 与 modelSha256 标识实际权重。profileId 标识处理配置，profileVersion 标识该配置的具体修订（例如推荐放大倍率/窗口变化）；schemaVersion 仅标识对应 JSON 对象结构，模型包、处理配置、运行配置、复原记录各自管理，不能以 ProfileVersion 代替 Schema 版本。版本独立演进：实现修复/性能优化更新 engineVersion，改变冻结算法语义更新 pipelineVersion，改变配置内容更新 profileVersion，结构兼容性变化按各自 Schema 规则处理。
- `:engine-android` 的每个 `engine-vX.Y.Z` 验收版本须声明支持的各独立 `schemaVersion`、已验收 `profileId/profileVersion` 与 `pipelineVersion`；主 App 使用当前固定 gitlink 声明兼容的配置。候选兼容性通过开发 CI 与实际验收核对，正式合并须绑定冻结 tag。功能协作冻结可更新引擎 Gradle 的默认 `engineVersion` 字符串，档案同时记录已测候选及最终版本。流水线、后端、Native、R8、依赖及其他运行输入如有变化，须用更新后的候选重新验收。正式配置不能伪装成未经冻结/验收的实验变体。effectiveConfig 是实际解析后的完整参数快照，不是配置版本号的替代；明确记录实际策略、后端、回退和混合执行及采样范围。
- 运行时依赖及权重是不同授权对象。QNN 可用性以实际构建变体、设备及运行验证为准，不因 UI 或模型声明而假定可用，不依据文档内容、类型或使用目的限制后端；CPU 联调不代表正式 HTP 交付。
