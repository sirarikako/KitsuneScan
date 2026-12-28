# 实施进度

## S24 存储管理（2026-12-28）

已完成设计与 Android 实现，包含存储概览、文档容量管理及旧进程临时文件补清。CI 和真机验收待确认。

## 当前验收状态（2026-12-27）

项目所有者已确认以下九项基础功能全部验收通过。设计基线沿用 V0.2（2026-12-04）。

| 模块 | 已验收范围 |
|---|---|
| 拍照、扫描与导入 | 系统相机、ML Kit 扫描、相册图片及 PDF 导入，保留原件并将工作图限制在 12 MP 以内 |
| AI 去手写与批量处理 | 单页和批量处理、扫描后自动进入去手写流程、原图与结果对照、逐页保存及失败重试 |
| 图像编辑 | 裁剪、旋转、透视校正、调整、滤镜、局部恢复与擦除笔刷 |
| 历史版本、草稿与中断恢复 | 查看及恢复历史版本、恢复已写入的草稿、继续批量任务中未完成的页面 |
| 打印与校准 | 多选设置原件尺寸、1:1 和指定尺寸打印、2 合 1 / 4 合 1、自动方向、打印预设及校准 |
| 证件排版 | 八种模板、拍摄或选图、正反面排版、水印、均光与参数设置、圆角预览及输出 |
| 导出与分享 | 图片和 PDF 的保存与分享、多页 PDF 导出 |
| 手动备份与还原 | 仅设置、设置和文档两种 ZIP 备份。完整包还原时默认追加文档，也可二次确认后覆盖全部已保存文档 |
| 界面、动画与缩略图性能 | 首页、搜索、文档详情、编辑工作区、设置与关于页，页面转场、预测性返回、缩略图持久化与缓存 |

本次确认覆盖上述功能和使用体验。跨设备还原、纸面尺寸误差及 QNN 性能基准等专项结果以各自的实测记录为准。

## 后续范围

- 阶段 04 保留外部 AI 和存储管理。手动备份与还原已完成。
- 阶段 05 保留文件夹、收藏、标签、OCR、CameraX 及其余专项适配。打印拼版已提前完成。
- 局部 AI 仍为 P1 暂缓需求，与已验收的局部修整笔刷分开安排。

## 历史实施记录

以下按开发时的状态保留，文中的待验收事项如已纳入上表，以本次确认结果为准。

S25 已实现两种手动 ZIP 备份和确认后还原。CI 与真机跨设备验收待确认。

**自动打印方向**　已实现逐页和逐格旋转、单页排版 PDF 横竖混排及手动预设兼容。自动验证见 PR，真机与纸面尺寸待验收。

**S04 多选原件尺寸**　已实现按选中页设置原件尺寸。自动验证见对应 PR，S25 真机验收待完成。

**工作图 12 MP**　已实现原件保留、导入与历史页等比限幅及统一解码。自动验证见对应 PR，S25 大图去手写和 1:1 实物打印待验收。

**S04 / S05 与 S13**　已实现图像跟随返回和单页去手写保存后直接回文档详情。自动验证见本次 PR，S25 观感与操作待验收。

**S38 多模板扩展**　规格及 Android 实现扩展至八个模板，保留既有身份证物理输出；本轮 S25 界面及打印机实物精度仍待验收，不沿用此前身份证真机结论。

**S38 证件排版**　已完成身份证模板设计与 Android 实现：S04 进入、正反面与水印、整纸相册 PNG、PNG/PDF 分享和系统打印。核心功能已获真机验收。本轮统一 S01/S04 多选图标、移除用途输入随键盘逐帧定位、增加系统文件选择器保存 PDF、统一保存与分享菜单。测试图与回归见对应 Draft PR；不改变 Room、文档或既有输出页。待本轮独立 Review、真机复核与实物量测。

**设置整理（S15–S20）**　设计与 Android 实现：四组首页、六个去手写参数页、引擎诊断与九种独立恢复范围。沿用既有偏好、任务快照、引擎与 Room v6。以当前 UI_DESIGN 为准，以下分阶段记录保留历史。CI 与截图见对应 Draft PR，独立 Review、S25 覆盖安装和真机观感待验收。

**编辑工作区第二阶段**　已同步设计与 Android 实现。四个工具返回保留，工具、候选、页面历史分离。进程死亡只恢复最近已写草稿。CI 结果见本次 PR，独立 Review 和 S25 真机验收待完成。

设计基线：V0.2（2026-12-04），已确认 23 项修改。

| 阶段 | 范围 | 状态 |
|---|---|---|
| 01 | 基础框架、M3、Room/资产提交、草稿、扫描/PDF 导入、四层编辑、统一渲染、AI Mock | 01-1～01-6 及 UI 整改已合并，真机与视觉验收通过 |
| 02 | 原件尺寸、PDF 输出、精准打印、安全边距、校准、预设 | 已合并（含 S09/S10/S28–S30 UI），PR #58 打印布局与校准真机验收通过，物理打印误差另行实测 |
| 03 | 真实本地 AI、模型、前台服务、任务恢复、比较、旧矩形兼容及历史版本 | 代码实现已合入 `main`（03-1～03-5 已合并）；个人 QNN 变体与私有交付接入已合并（PR #23）；`external/engine` 钉死冻结 tag `engine-v1.0.0-rc1`，真机 QNN HTP 冒烟可用；功能验收通过，量化基准另行记录 |
| 核心功能补完 | 自由恢复笔刷、自由擦除笔刷 | S36 已实现，局部编辑统一由 S36 承担 |
| 随后：集中改善 | 阶段 01～03 及两支笔刷的 UI、操作流程、问题修正、回归与真机验收 | 已验收 |
| 原 04 剩余范围 | 外部 AI、存储管理 | 暂缓，需求保留 |
| 原 05 剩余范围 | 局部 AI、文件夹/收藏/标签、OCR、CameraX及其余专项适配 | 暂缓，局部 AI 保留为 P1。已有功能按计划适配与验收。 |

[编辑器会话重构](ARCHITECTURE.md#单页编辑会话与预览)（#55）在 #51、#54 基线上完成 Android 实现与回归用例，保留 Room、引擎和原有视觉交接。模拟器及两种固定签名构建的结果与同用例性能对照按 PR 的具体 HEAD 记录。尚待独立 Review 与 S25 验收。

S01 首页调整：标题左侧使用品牌图标，网格／列表及最近修改／按名称排序写入本机 UI 偏好。Android 已实现并新增重建回归用例，CI 与真机验收待完成。

01-1：工程骨架、V0.2 文档、M3 空态、版本契约和测试 Mock 已合并（PR #1，CI 通过）。
01-2：Room 十个核心实体、文档/页面及草稿仓库、资产写入日志和异常恢复、校验读取、编辑快照冲突检查；新增 API 36 数据库/文件仪器测试和 schema artifact。首轮 CI #47278179694 已通过（含 API 36 仪器测试）；实际生成的 schema v1 已纳入版本管理，最终 CI #47279082416 通过，PR #2 已合并。
当前限制：尚未连接 UI 或扫描导入；资产内容格式/尺寸由后续导入器验证；资产提交和页面关联分开，已完成但未关联的资产保留，暂不自动回收；任务队列、删除/重排、草稿防抖 UI、完整渲染及其他阶段实体未实现。现有文件提交协议覆盖进程中断，不宣称硬件断电原子性。尚无实机验收。

待验证：模型授权；Lab 连续推理和品质；PDF 引擎；实际打印误差；Session 超时；外部 API 对齐；小米13系统兼容。5mm/120秒/300 DPI 为初始参数，允许实测调整。设计基线不意味着代码完成。

01-3 首批：ML Kit BASE JPEG、系统相机全分辨率、图片/PDF 导入，Room v1->v2 首轮 CI 已通过；资产预约与待导入关联原子记录，启动恢复 READY 资产并事务关联页面；同一 PDF 的页面作为一个文件批次提交。首页/详情/缩略图、重命名及页序调整。初始限制每文件 512 MiB、PDF 500 页、单页 40MP，PDF 300 DPI（可选 150/200/600），错误保留已提交页。尚待最终 CI/实机验证、安全回收、手动四点裁剪、未完成输入 URI 的重新选择、完整编辑与预览。

01-3 新增 6 项仪器测试（图片导入、PDF 共享资产与尺寸、READY 恢复幂等、损坏图片、页序、v1->v2 迁移）。当前缩略图最长边约 512px；仅基准预览，不用于最终输出。首轮 CI #47280957608 全绿；v2 schema 与 CI 产物 blob SHA 完全一致，已提交并恢复严格 schema 检查。新增长按多选、确认删除文档及页面、事务清理版本/草稿/待导入关系和页序压缩；保留底层资产以避免误删共享 PDF。新增两项删除仪器测试，待最终 CI。拖拽排序（现有上下移动可用）、安全 GC、完整 URI 队列恢复、四点透视与编辑器仍未完成。

01-3 PR #3 已合并（59091e9）。01-4 首批：四层统一渲染器（Geometry→Restoration→Mask→Adjustment）、几何四点与视觉参数、原件不可变、旋转/翻转/裁剪/透视/拉正、亮度/对比度/锐化/滤镜、草稿事务保存、会话撤销重做、恢复及完成/放弃。文档缩略图跟随正式版本。尚待 CI 与实机验证。当前裁剪/透视角点拖拽；滑杆释放时持久化，无实时滑杆预览；比例预设、渲染缓存/分块大图待补。默认输出像素预算 16MP，超限明确失败；预览最多 1440px，缩略图 512px。撤销重做会话栈暂不跨进程持久化，恢复草稿可回到进入时版本。真实 AI 与矩形恢复交互后续接入。

新增 6 项 API 36 编辑/渲染测试：旋转裁剪像素坐标与源文件不变、预览/原尺寸坐标及滤镜、恢复遮罩先于调整、几何失效与撤销、草稿恢复与放弃、物理尺寸及渲染预算。最终结果待 CI。

01-4 首轮 CI #47284618209 全绿（含原有 6 项编辑/渲染仪器测试）。追加比例预设（自由、原比例、1:1、3:4、4:3、9:16、16:9、A/B 纸比例横纵向），固定比例角点拖动；调整滑杆采用 80ms latest-only 720px 临时预览，不产生数据库版本，释放后正式保存并渲染 1440px。无变化裁剪/透视不创建版本、不解除 AI 结果关联。新增比例及 no-op 回归测试。待最终 CI 和实机验证；完整跨进程撤销栈、大图分块、缓存仍待完善。

01-4 PR #4 已合并（53abdaa）。01-5 首批：串行 RestorationCoordinator、Debug-only Mock Engine、准备/加载/模拟步骤/保存事件、失败与取消、同几何基线前后比较（分割/单图/并排）、用户确认应用与草稿 token/generation/revision 冲突校验、编辑历史撤销。Mock 输出为带 MOCK - NOT AI 水印的几何基线图，不进行去手写；Release 不包含 Mock 实现，禁止将 Mock 产物视为真实 AI。未确认产物仅保留资产，未关联页面；后续安全 GC。当前单页、进程内串行、无持久化队列及前台服务；进程终止不恢复未确认结果，已提交草稿不受影响。正式任务持久化/批量恢复及真实 AI 在阶段 03，矩形恢复交互尚待实施。待 CI/实机验证。

新增 6 项仪器测试：确认前不写编辑版本、版本冲突、删除页防复活、失败/错误结果、取消释放、重复应用保护。CI 同时编译 Release 以验证不依赖 Debug 模拟实现。测试结果待 CI。

01-5 PR #5 已合并（e71d409），CI #47287648293 全绿。01-6：修复未完成资产读取异常的即时状态记录，验证复原输出真实像素尺寸，保存所选文档的 SavedStateHandle，清理编辑会话引用，新增首页恢复草稿入口。增加 3 项真实 Compose UI 测试（旋转/撤销/重做/提交/重新打开/放弃，Mock 放弃与应用，Activity recreate），以及导入失败和错误尺寸回归。固定签名工作流仅 main 手动触发、私钥通过 Secret，不对 PR 暴露；尚未配置密钥或验证实际签名。详见 [阶段 01 验收](PHASE_01_ACCEPTANCE.md)。当前为验收准备，CI 与实机验证均未完成，不宣称阶段已完成。

01-6 PR #6 已合并（604304d），CI #47290070567 全绿；实机与固定签名仍待验证。

02-1～02-6 整体开发分支：原件尺寸（用户确认、PDF、文档后续图片默认、单页覆盖及撤销）、统一渲染 PNG/多页 ZIP、PDF 与分享/SAF 保存、文档详情所选/全部页导出、毫米布局（原件1:1/指定/适合/填满、等比开关、四边边距、位置）、同坐标布局预览、PrintDocumentAdapter（媒体纸张及系统边距验证、页范围、取消）、校准页及本地误差记录、预设保存/加载/覆盖/删除/默认。未进行实际打印补偿。禁止 Mock 正式输出。Room schema v2 不变，预设、文档默认及校准记录暂使用私有 SharedPreferences。新增布局 JVM 测试、PDF/PNG/尺寸/预设仪器测试。Lab main 尚无 PDF 实验，Android PdfDocument 仅可替换的栅格化初版，不宣称最终选型或保留 PDF 矢量；16MP 单页、120MP PDF 累计预算，超限拒绝、不静默降采样；页面 MediaBox 整数点舍入，图片区域使用浮点 pt；驱动实际精度、内存、嵌入分辨率、体积、阅读器兼容性待实验。SAF 写入非原子，导出临时文件与分享缓存后续需安全清理；固定签名、进程恢复及真实打印仍待验收。

补充：输出范围内批量确认原件尺寸（默认仅未知页，显式解锁可覆盖）、冲突时整批回滚；PDF 原始导入 DPI 取样不随裁剪而降低；新增两个仪器回归测试。共5项 JVM布局测试、7项仪器输出测试待 CI。缓存分享文件超过24小时在新导出时清理。

## UI V0.2 基线恢复（仅设计文档）

依据 main d7c3f3d 对照 V0.2 原型：原 UI_DESIGN 仅摘要，本次恢复详细规范、S01–S35 逐页布局、21 个静态页面/状态原型及 UI 验收组 U01–U08；不修改功能优先级和现有 App 源码。

待按基线独立整改与验收（代码静态检查，非真机截图）：
- S01/S04：字符替代图标、网格8dp间距、详情常驻上下移动按钮及独立悬浮添加入口，与目标 Material 图标、12dp网格、拖动排序和 BottomAppBar 内 FAB 不一致；核对搜索/排序、设置、输出动作及选择态。S01列表模式需使用横向元数据布局。
- S05/S06：字符撤销/重做、可横向滚动工具按钮及小型裁剪对话框与目标固定四工具、全屏几何画布不一致；页间导航、同步缩放及大图体验仍需补齐和实机验证。
- S09/S10/S28–S30：当前 OutputScreen 集中输出操作，按正式设计核对导出/打印入口、固定主动作、纸张和尺寸设置顺序、预设及校准布局；保持现有物理尺寸和输出业务契约。
- S15–S17/S35：独立设置、动态主题等未完成项见阶段01验收；不将现有实现视为设计变更。
- S11–S14/S19/S31 等随真实 AI 阶段实施；Mock 比较弹窗仅为阶段01测试，不是最终页面。

验收：文档及静态原型覆盖检查；本 PR 不改变可执行代码，不宣称 Android CI、实机、NPU 或打印验收已完成。后续 UI PR 按 UI_DESIGN 的 U01–U08 及截图证据审查。

PR #8 复审补充：S10 增加按原件1:1/解除比例锁的指定尺寸越界两态，统一毫米预览比例；S30 补实际四边刻度与可选边距/横纵实测记录；S05/S13/U03/U06 明确原始像素级查看。修复 S06 重复标题及 S15 重叠，补 S01 列表、S04 多选、S07/S08、S09、S16、S29。上述为目标设计，原像素区域渲染及校准边距记录仍需后续代码整改、实机验收；本 PR 未实现这些功能。

## M3 Design System 基础整改

基于 58bf86c；S15/S16/S17/S27/S35、U07/U08 及现有 S01/S04/S05/S09 共通组件。新增 core/designsystem：品牌指定色与同种子 M3 全角色生成、动态色、自定义十六进制种子、明暗模式、系统栏、Typography/Shapes、间距、独立中性画布、Google Material Icons 矢量及共通顶栏/图标按钮/工具/弹窗/Sheet/ListItem。新增设置页及实际生效的语言、扫描方式、PDF DPI、画布和主题偏好，使用独立私有 SharedPreferences；未实现入口隐藏。详情 FAB 嵌入底栏，编辑工具固定等宽，保留原业务回调及测试 tag。MaterialKolor 4.0.5 和 Material Icons 附许可。未改 SDK、数据库、图像处理、AI、打印业务及 UI_DESIGN。

新增主题 token/偏好持久化及 Activity 重建测试，调整既有编辑流程测试。待 CI；本环境无 Android SDK/设备，未运行 Gradle、未取得截图。S01 完整列表/搜索、S04 选择及拖拽、S05/S06 全屏几何/原始像素、S09/S10/S28–S30 独立布局、S17 默认滤镜和未实现阶段设置仍按基线专项实施。大字体、横屏、TalkBack、实机动态色需验收；不宣称 U01–U08 全部通过。

PR #9 Review 小修：679cbe8 的 verify #47304750449 已通过（Debug/Release、JVM、Lint、API 36、Room schema）。本次仅给导入来源 Sheet 增加纵向滚动、使共通 SettingsEntry 容器透明以适配父级颜色，并增加动态色、自定义种子应用/取消、画布、默认扫描方式和 PDF DPI 的 UI/持久化回归测试（含 Activity recreate 及导入默认 DPI 检查）。SharedPreferences 暂保留，DataStore 迁移不在本 PR 范围。新增测试待新提交 CI；未在本地运行 Gradle，横屏/200% 字体实际布局仍需验收。UI_DESIGN 和后续专项不变。

## UI 03：S01 首页与 S04 文档详情

基于 main 8d4d1be（PR #9 已合并）。按 UI_DESIGN 的 S01/S04、U01/U02：搜索顶栏、排序菜单、双列/真实横向列表、卡片日期与页数/更多菜单、上下文多选顶栏、隐藏常规 FAB、详情元数据和嵌入 FAB、拖动排序（事务提交及无障碍上下移动）、选中/全部页输出。首页多文档导出复用现有输出入口，按文档显示顺序及页序读取已提交版本；不改变输出渲染及打印规则。原件尺寸菜单复用现有尺寸确认契约。真实 AI 未实现，详情不开放假入口。未改 UI_DESIGN、Room schema、编辑器、真实 AI、输出布局或其他阶段。

本环境无 Android SDK/设备，未本地运行 Gradle 或获取截图；待 CI 与 S01/S04 360/412dp、深浅色、200% 字体、拖动手势实机验证；不宣称 UI 专项验收已完成。

UI 03 补充：搜索/布局偏好保留在页面导航期间；已知标准纸张摘要、详情恢复范围及选择模式；网格拖动在父容器捕获手势，支持边缘滚动、目标高亮、跨可见区域排序与取消，事务验证输入页序。新增两项数据仪器测试（拖动事务/过期输入、多文档已提交快照顺序）及两项 Compose 测试（搜索/真列表/选择、实际拖动及详情选择）；待 GitHub Actions，未本地运行 Gradle。多文档导出只复用现有单输出流程，隐藏仅适用于单一文档的尺寸修改入口。

PR #10 Review 小修：S01/S04 共用 PageThumbnail 背景改用 M3 surfaceContainerHigh，失败文字改用 onSurfaceVariant，专业编辑画布保持独立中性色。新增首页两文档（2+3 页）多选导出 Compose 回归测试，另建未选文档（1 页）验证输出范围仅 5 页。未修改排序、事务、多文档快照、UI_DESIGN、Room schema、输出布局或其他阶段。待本次提交 CI；仍需浅色/深色/动态主题实际缩略图截图及既有 U01/U02/U08 视觉验收。


## UI 04：编辑器改造（S05–S08、Debug S13）

基于 main 3da15d8（PR #10 已合并）。重建编辑器画布、固定翻页和工具入口、全屏几何操作（确认前不写草稿、重置、遮罩及网格、透视）、调整/滤镜面板、Mock 全屏比较；沿用统一渲染器和草稿事务。调整释放写入草稿，取消回到面板进入版本；翻页前确认保存/放弃。缩放时请求原尺寸渲染，受现有 16MP 输出及源图预算约束，不能加载时明确标记预览；尚无按视口分块实现。未改变 Room schema、正式输出、真实 AI 或 UI_DESIGN。原件尺寸从页码菜单进入，保留现有尺寸编辑；未实现的默认滤镜、几何旋转复用 AI、角度实时预览以及高分辨率超预算分块仍待完成。新增裁剪取消、翻页及更新既有旋转回归；未在本地执行 Gradle（无 Android SDK），待 CI 和 U03/U04/U06/U08 实机截图、手势、高清细线及内存验收。不宣称全部专项通过。

PR #11 Review 修正：拉正使用同一几何渲染器生成 960px latest-only 临时预览（80ms 防抖，角度非零时显示确认效果，归零可继续调整角点）；Mock 比较分割线与手柄按 Fit 图像实际边界和缩放/平移计算，支持画布内直接拖动；S17 默认滤镜保存到现有 UI 偏好，新导入的图片/PDF 页面在初始版本事务内写入 L4 参数，既有页不变，待恢复导入按实际链接时设置。新增导入默认滤镜、脏页翻页保存/放弃/继续、调整取消、滤镜撤销重做、1800×2400 原尺寸加载及 Mock 手柄测试。超预算分块渲染和 90° AI/遮罩复用登记为独立遗留，不扩展到真实 AI/区域恢复或 05。未运行本地 Gradle，待 CI；U03/U04/U06/U08 视觉验收未完成。

PR #11 CI #47315935375：构建、JVM、Lint、schema 通过，API36 的四项几何相关 UI 测试在等待 editor-rotate 时超时；调整取消/滤镜、Mock 比较、高清加载及默认滤镜导入测试通过。修正几何首帧预览复用、按几何 ID 隔离异步预览、固定工具行、失败提示及测试超时诊断。未删除测试或放宽超时；新提交待 CI。报告无界面截图，根因仍需通过复跑确认。

PR #11 CI #47318479726：仍有四项几何 UI 测试失败。控件树显示点击裁剪后仍停留在主编辑器（editor-done 可用，editor-tab-0 存在，geometry-tools 不存在），此前预览/工具行修正未解决入口问题。本次将编辑工具路由改为 ViewModel 会话状态枚举，明确四个入口及互斥全屏分支；新会话重置为 MAIN，保留所有几何、草稿、渲染契约。测试新增进入几何后主工具消失的断言，保留原超时及功能检查。待新 CI 验证实际原因是否已消除。

PR #11 CI #47320019692：56 项测试，52 通过、4 失败，仍为进入裁剪后等待 editor-rotate 超时；控件树停留 MAIN，无 App 崩溃。此次仅将裁剪入口改用 Material3 可点击 Surface（同尺寸/图标/标签），不改页面结构或共通工具；增加入口回调、路由接受/拒绝及实际呈现的 Logcat 诊断。既有几何流程以真实触摸点击进入，另增无障碍语义 OnClick 入口测试，保留所有原有旋转/草稿/翻页断言，不放宽超时。尚无证据确认原控件的具体事件丢失原因，待 CI 验证。

PR #11 CI #47321678241：57 项测试，52 通过、5 失败。实际解包 XML 和逐用例 Logcat 后确认所有裁剪点击（触摸和语义）均进入 GEOMETRY，首次绘制后 2–12ms 自动切回 MAIN。根因 GeometryScreen 的 Path().apply { close() } 中 close 被外层退出 lambda 遮蔽；用本地 kotlinc 独立最小复现验证调用外层 lambda 而非 Path.close。将页面回调重命名 onClose/onApply，显式 this.close() 闭合路径；恢复共通 ScanTool 裁剪入口、移除临时路由日志，保留实际触摸和无障碍入口回归及全部原测试。无 Android SDK，待新 CI 确认；不改设计或其他阶段。


UI 05（独立 PR）：重写 S09/S10，导出和打印分别使用固定顶栏、独立滚动内容及固定主动作，格式单选、文件名、纸张方向、毫米字段、尺寸摘要、预设和校准全屏表单。保持原输出渲染、严格尺寸校验、Mock 禁止及 Room schema。校准记录新增可空四边测量值，旧记录按未知读取，不自动补偿。新增导出固定动作回归断言。当前质量仅显示现有无损/栅格化能力，不提供未实现选项；校准纸边刻度、共享校准预览及更多 UI 验收仍待补齐。未在本地运行 Android 构建或实机截图，待 CI 验证。

PR #12 Review 修正：校准预览与 PDF 共用 CalibrationArtwork（PDF pt 坐标、统一线条、标尺、标签与安全区域；系统实际打印边距仍可不同），S30 独立纸张/模式并保持页面和测量输入，导出/打印分别保存滚动状态。S29 预设摘要本地化并包含纸张、尺寸、位置和边距；标准/自定义纸张状态明确区分。新增 Compose 导出往返、固定动作、原件未知、指定尺寸越界、辅助线不影响限制、纸张选择、校准输入测试；新增校准记录可空边距及非法值回归。首轮 60e6438 CI #47331143370 通过，本轮待 CI；未本地执行 Gradle、未完成 U08 与真实打印/实机视觉验收，不改变正式设计、Room 或 PDF 引擎选型。

## 共通 Android 开发与交付规约

基于 main `48895a0`（已合并 PR #12）。检查了开放 PR #13 与未建 PR 的临时引擎计划分支；两者未修改应用标识、版本号、签名、Room Schema 或本次新增测试。测试计划在前部维护共通门禁，保留 #13 在文末追加的引擎验收位置。本次限于协作规约、测试与 APK 交付，不改变现行设计基线及阶段。

PR #14 建立 KitsuneScan 固定测试证书基线。[Android 运行 #56](https://github.com/sirarikako/KitsuneScan/actions/runs/47508189254) 验证了该证书及 API 36 模拟器 Debug → Release → Debug 覆盖安装的数据保留。A12 真机验收另行记录。现行流程见[固定签名 APK 交付](PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)。

## 阶段 03-1：`:engine` 子模块接入、薄适配层与协调器改造（候选联调）

基于 main `d677d69`（已合并 PR #13、#14；检查未建 PR 分支 `docs/tmp-engine-integration-plan` 仅含临时文档，不影响 Room、应用标识、签名或版本号）。通过 `external/engine`（`git submodule`）固定引用 `KitsuneScan.Lab.Android` 候选提交 `fe36dce`（已包含 PR #10 契约加固），`settings.gradle.kts` 仅挂载 `external/engine/engine-android` 为 `:engine`，主仓通过 `missingDimensionStrategy("runtime", "standard")` 固定消费合规变体且不启用 `@ExperimentalRestorationApi`。

新增薄适配层 `LocalRestorationAdapter`（L1 原尺寸几何输入、超 `OutputGrid.MAX_INFERENCE_PIXELS` 显式失败、后台单线程串行推理、无重入进度转发、基于实时 `Job.isActive` 的安全取消检查点与 `AtomicReference` 输出 Bitmap 零泄漏回收、模型兼容性验证 `validateModel`、生命周期信号转发及 `RuntimeConfig.cacheDir` 隔离）；扩展 `RestorationResult` 携带版本化 `configJson` 与实际执行元数据，改造 `RestorationCoordinator` 对声明管理 Session 生命周期的引擎不再逐次 `release()`，并在 `RestorationRow` 持久化真实 `actualBackend` 与 `configJson`（保留旧 Mock 回归，不修改 Room Schema 或 UI）。CI 增加子模块拉取、NDK `27.2.12479018`/CMake `3.22.1`、合成 ONNX 夹具生成、`:engine` 单测/Lint、APK 16 KiB 与非 QNN 检查以及 API 36 模拟器端到端真实合成推理测试（`LocalRestorationIntegrationTest`，含 49 块多分块提前终止取消回归）。

PR #15 Review 修正：修复原 `invokeOnCompletion` 默认在协程彻底结束后才置位导致取消无法实时透传引擎及 `withContext` 返回瞬间可能漏回收输出 Bitmap 的 P1-01 问题；经维护者明确批准本次采用方案 A（候选联调例外，允许固定候选提交 `fe36dce` 先行合入 `main` 以推进 03-2/03-3 联调，但不放宽正式发布基线）。待完成：ARM64 真机画质/性能/连续运行验收及 `engine-v1.0.0` 不可变 tag 与 `docs/releases/engine-v1.0.0.md` 验收档案（正式交付前切至不可变 tag 并启用 CI tag 强校验）、QNN HTP 许可与实机验证、阶段 03 后续的模型管理持久化与 S18/S19/S20/S11/S12/S13/S31 UI。

## 阶段 03-2：模型包持久化（Room v2→v3）与 S18/S19/S20 设置 UI

基于 main `be3524e`（PR #15 已合并；未建 PR 分支 `docs/tmp-engine-integration-plan` 无代码/Room 冲突）。新增 Room 实体 `ModelPackageRow`（表 `model_packages`，唯一索引 `(sha256, tile)`）、`ModelPackageDao` 与显式非破坏性迁移 `MIGRATION_2_3`（保留 v1/v2 历史快照与既有文档/复原记录）；实现 `ModelRepository`（独立 `models/` 与 `.staging/` 原子落盘、导入时调用 `:engine` `validateModel` 自动识别 512/256 分块并校验 SHA-256 与 STRnet2 契约、失败/重复保留已有模型、删除模型清理二进制并自动补位默认模型但不影响历史复原图片）和 `LocalAiPreferences`（持久化 S18 后端与高级选项，不改动历史版本）。

按 `docs/UI_DESIGN.md`（S15/S18/S19/S20）与 `02-restoration-models.svg` 接入设置入口：S15「扫描与编辑」新增「本地 AI」与「模型管理」；S18 提供默认模型入口、自动/NPU/CPU 后端单选及真实设备可用性说明、只读推荐配置、默认折叠高级设置与引擎诊断/手动释放 Session；S19 提供空态、多模型卡片（默认项 `primaryContainer`）、更多菜单（设默认/删除）与系统文件选择导入（隐藏未授权在线下载）；S20 提供完整元数据、折叠技术参数、设默认及二次确认删除。

测试覆盖：`ModelRepositoryUnitTest`（JVM）、`DatabaseMigrationTest`（v1→v3 与 v2→v3 显式迁移）、`ModelRepositoryIntegrationTest`（API 36 模拟器真实合成 256/512 ONNX 导入、损坏/重复保留旧模型、启动恢复清理未登记孤儿 `.onnx`、删除后历史复原可读可渲染）、`LocalAiSettingsTest`（S15→S18→S19→S20 Compose 交互、不可用 NPU 禁用断言与重建持久化）。

PR #16 Review 修正：S18 在 NPU 不可用时禁用选择并保留原因说明（引擎层手动 NPU 不静默回退约束不变）；`ModelRepository.recoverStaging()` 启动恢复时额外清理专用 `models/` 目录中未被 `model_packages` 登记的孤儿 `.onnx` 文件（不触碰文档/复原资产目录）；裸 `.onnx` 手动导入明确写入 `supportsHtp = false` 并在 S20 技术参数如实展示未验证状态（零 Room Schema 变更）。当前阶段 03-2 支持裸 `.onnx` 手动导入并自动识别 STRnet2 256/512 分块与基础元数据，完整 ONNX+JSON 模型配置包解析留待多模型阶段。待完成：真机视觉/大字体/窄屏截图验收、阶段 03-3 编辑器去手写真实入口（S11/S12/S13/S31）及真机验收冻结 `engine-v1.0.0` tag。

## 阶段 03-3：编辑器真实本地 AI 入口（S11/S12/S13）与矩形区域恢复（S31）

基于 main `aaee0d9`（PR #16 已合并；无其他开放 PR，Room Schema 保持 v3 不变）。打通编辑器真实本地 AI 去手写全链路与 L3 矩形区域恢复：

- 仓库与适配层修复：`DocumentRepository.renderSnapshotForGeometry` 优先解析活动编辑草稿的当前几何版本，修复用户在编辑器内裁剪/旋转草稿后直接运行真实本地 AI 的快照解析；`applyRestorationCandidate` 支持随复原候选原子写入可选 `MaskRow`；新增 `saveMaskChange` 支持对已有对齐复原结果增删/撤销 L3 遮罩；新增纯 Kotlin `MaskRect` / `MaskRegions` 规范化坐标模型及与 `PageRenderer` 严格一致的 `[[l,t,r,b],...]` JSON 编解码。
- S11 去手写方式：Release 与 Debug 均开放编辑器底栏「去手写」入口（`editor-tab-3`）；已安装默认模型展示 `primaryContainer` 本地 AI 卡（模型名、无需联网），未安装时展示明确空态并一键直达 S19 导入且返回不丢草稿；提供「处理设置」直达 S18、全宽「开始处理」主按钮、以及「区域恢复」入口（无对齐复原结果时禁用并显示原因）；Debug 构建保留明显分隔的模拟测试区与既有 `PhaseOneFlowTest` 回归兼容。
- S12 进度与 S13 结果比较：真实 AI 与 Debug Mock 明确区分文案与标识，初始化/加载/保存阶段 indeterminate、分块推理阶段 determinate（`completed / total`）并支持安全取消；S13 支持分割线/处理前/处理后/并排模式、双图同步缩放与高分辨率重载、以及按 S13 顺序排列的「重新处理」「区域恢复」「应用结果」（窄屏两行不截断，真实 AI 不再展示 Mock 警示条）。
- S31 矩形区域恢复（`RegionRestoreScreen`）：全屏中性灰画布、实时 `PageRenderer` L3 遮罩渲染预览、多矩形添加/点击选中/拖动移动/四角缩放/删除/撤销/应用，取消或返回不修改草稿与正式结果；L4 全局黑白滤镜启用时显示灰度影响提示；支持从 S13 比较页（应用前预编辑）与编辑器已复原页（直接编辑并接入撤销/重做栈）双路径进入。

测试覆盖：`MaskRegionsTest`（JVM 坐标校验、边界钳制、四角缩放与 JSON 往返）与 `EditorLocalAiAndRegionRestoreTest`（API 36 模拟器端到端：空模型直达 S19 并返回、草稿旋转后真实合成 ONNX 推理→S13 比较→S31 添加/撤销/应用矩形→原子提交与渲染验证、编辑器直入 S31 黑白滤镜提示与撤销/重做回归），并保持既有全部单测、Lint、Schema 及仪器测试通过。本环境无本地 Android SDK/真机，未执行本地 Gradle 与真机截图；待 GitHub Actions CI 验证及后续阶段 03-4（多页批量前台服务/中断恢复）与真机视觉/性能验收。

PR #17 Review 修正（P2-01）：从 S31 返回 S13 刷新候选比较预览期间，显式展示加载态并禁用「应用结果」按钮；若刷新失败则明确报错并提供重试，不再静默保留旧图并允许确认。

## Android 合并前 APK 交付

基于 main `733e14b`（PR #17 已合并），参照 KitsuneApp main `2be779f` 的精确分支授权，把触发与签名授权纳入 Android 开发任务。现行规则见[固定签名 APK 交付](PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)。本次仅调整 Android 工作流与交付文档。

自动验收应核对[本次分支运行](https://github.com/sirarikako/KitsuneScan/actions/workflows/android.yml?query=branch%3Achore%2Fandroid-premerge-apk)：推送运行须通过完整 CI、证书和覆盖安装数据保留验证，再上传 Release 与 Debug；PR 运行须通过普通 CI 并跳过签名。具体运行及产物记录在本次 PR。A12 真机验收单独记录。

## 阶段 03-4：多页批量本地 AI 处理、前台服务（`mediaProcessing`）与中断恢复（Room v3→v4）

基于 main `9f1e0a6`（PR #17、#18 已合并；无其他开放 PR，本次在 `android.yml` 授权 `feat/phase-03-batch-processing-fgs` 合并前产出固定签名 Release/Debug APK）。实现多页批量去手写、持久化任务队列、前台服务通知与启动中断恢复：

- Room v3→v4 非破坏性迁移：新增 `ProcessingJobRow`（`processing_jobs`）与 `ProcessingJobItemRow`（`processing_job_items`，级联外键），`ProcessingJobDao` 及显式 `MIGRATION_3_4`（保留 v1/v2/v3 历史 Schema 与数据，不清空数据库）；创建任务时冻结默认模型身份（ID/版本/SHA-256）、后端/参数配置以及每页已提交的 `PageHead`（`revisionId`/`generation`）与 `geometryId`。
- 串行批量协调与前台服务：实现 `BatchRestorationManager` 与 `BatchRestorationService`（`FOREGROUND_SERVICE_MEDIA_PROCESSING`），跨页复用引擎 Session，逐页经 `DocumentRepository.commitBatchRestoration` 原子发布新版本；存在活动编辑草稿或几何/版本变更的页面标记 `SKIPPED_CONFLICT` 自动跳过，绝不覆盖未保存草稿；支持通知栏实时页/分块进度、通知点击重入 S12、通知/页面取消（保留已完成页）、Android 15+ `onTimeout` 优雅暂停为 `PAUSED_INTERRUPTED`，以及 `ScanData` 启动恢复与冻结模型一致性校验（恢复时不重复推理已完成页，模型被删除时不静默替换）。
- UI（S04 / S11 / S12 / S34）：S04 底栏按设计顺序开放「去手写 / 导出 / 打印」+ 嵌入添加页 FAB，多选顶栏同步支持所选页批量去手写；S11 批量弹层展示范围页数、本地 AI 模型卡、处理设置入口与草稿跳过提示，点击开始后逐页自动保存为新版本；S12 展示总进度、实时分块进度、逐页状态列表及「后台运行 / 取消 / 继续未完成页 / 重试失败页」动作；S01/S04 统一 S34 恢复中心同时覆盖未提交草稿与中断批量任务，运行中展示可点击重入横幅。

测试覆盖：`DatabaseMigrationTest`（v1→v4、v2→v4、v3→v4 显式迁移及级联删除）、`BatchRestorationIntegrationTest`（API 36 模拟器多页真实合成 ONNX 批量原子提交、草稿冲突跳过与仅重试失败页、模拟中断启动恢复且不重跑已完成页、冻结模型缺失拒绝静默替换与取消保留已完成页）与 `BatchProcessingUiTest`（S04→S11→真实 `BatchRestorationService`→S12 全流程与 S01→S34 恢复继续端到端 Compose 测试）。本环境无本地 Android SDK/真机，未执行本地 Gradle 与真机截图；待 GitHub Actions CI、Room v4 Schema 核对、固定签名 APK 覆盖安装验证及真机验收。

PR #19 Review 修正（3 P1 + 1 P2，零 Room Schema 变更）：① 扩展 `observeActiveOrInterruptedJobs` 包含 `PARTIAL_FAILED` / `FAILED`，在 S34 恢复中心开放「查看 / 重试」与「清除记录」，解决后台失败后无法重入 S12 重试失败页的问题；② 新增 `BatchRestorationManager.launchJobInForeground` 与 `ensureJobNotStuckActive`，统一捕获首次启动/继续/重试时的前台服务启动及执行异常，立即转回可恢复状态并提示错误，防止任务滞留 `QUEUED`/`RUNNING` 阻塞后续任务；③ `DocumentRepository.deletePages` 事务内同步重算受影响批量任务的 `totalItems`/`completedItems`/`failedItems`/`status` 并清理空任务；④ 仅当显式调用 `cancelJob` 时写入 `CANCELLED`，系统超时与 `Service.onDestroy()` 协程取消统一转为 `PAUSED_INTERRUPTED` 保持可恢复。补充上述场景的数据集成与 Compose UI 回归测试。

## 阶段 03-5：S14 历史版本、引擎生命周期信号接线与阶段 03 代码收尾

基于 main `df570b4`（PR #19 已合并，Room Schema 保持 v4 不变）。补齐阶段 03 最后两项主 App 代码能力并清理工作流/进度表：

- **S14 历史版本（`VersionHistoryScreen`）**：在编辑器页码菜单新增「历史版本」（`editor-history`）；新增 `DocumentRepository.pageRevisionHistory` 与 `deleteHistoricalRevision`（零 Schema 变更）；按时间倒序展示单页所有保留的不可变快照（缩略图、时间、分辨率、处理方式/实际后端、恢复区域数、当前/已提交标记），对与当前几何不同的历史快照显式标注「几何版本不兼容」；点击预览完整快照并确认切换（恢复完整快照而非套用不兼容 AI 结果，且纳入编辑撤销栈）；仅允许清理未被当前工作草稿、已提交版本、草稿基线或活动批量任务引用的历史记录，绝不删除原图与在用资产；仅单版本时显示清晰空历史提示。
- **引擎生命周期信号接线**：新增 `KitsuneScanApplication`（注册于 `AndroidManifest.xml`）与 `ScanData.peek()`，在退后台（`ActivityLifecycleCallbacks` / `TRIM_MEMORY_UI_HIDDEN`）与内存压力（`TRIM_MEMORY_BACKGROUND`）时向 `LocalRestorationAdapter.onLifecycle` 转发 `BACKGROUND_IDLE` / `MEMORY_PRESSURE`；在 `ModelRepository` 切换或删除默认模型时转发 `MODEL_SWITCHED`；在 `LocalRestorationAdapter` 维护 `isProcessing` 并联动 `BatchRestorationManager.liveProgress`，确保运行中的单页或批量推理绝不释放活跃 Session。
- **工作流与进度表整理**：清理 `android.yml` 已合并的旧分支授权条目并授权 `feat/phase-03-history-and-lifecycle` 合并前固定签名验证；同步更新本文档顶部阶段状态总表。

测试覆盖：`VersionHistoryAndLifecycleTest`（API 36 模拟器：空历史保护当前版本不可删、旋转后标注几何不兼容并确认切换回完整 AI 快照、安全清理未用历史且保留原图与当前版本、单个损坏快照不拖垮历史列表且可安全清理、仅改打印物理尺寸不误报几何不兼容、默认模型切换与 `TRIM_MEMORY_BACKGROUND` 释放空闲缓存 Session、以及批量推理期间退后台延迟至任务完成后立即释放 Session 验证）。本环境无真机与本地 Android SDK，未获取真机截图；待 GitHub Actions CI、合并前固定签名 APK 验证以及后续真机实测与 Lab `engine-v1.0.0` 正式 tag 冻结。

PR #20 Review 修正（4 P2，零 Room Schema 变更）：① `DocumentRepository.pageRevisionHistory` 改为逐版本容错读取（抽离 `loadRenderSnapshotInTx` 避免嵌套事务污染），单个历史快照文件丢失/损坏时不再导致整页历史列表为空或误显「仅有一个版本」，S14 继续展示全部可读版本并将损坏条目标记为「版本不可用」、禁止切换且在满足安全条件时允许清理；② `LocalRestorationAdapter` 维护待处理生命周期信号与单页/批量活跃计数（`beginBatch`/`endBatch`/`scheduleLifecycle`/`clearPendingBackgroundIdle`），联动 `KitsuneScanApplication.isInBackground` 与 `BatchRestorationManager.runJob`，推理或批量任务期间收到的退后台/内存压力/切换模型信号不再丢弃，而在任务结束且空闲时立即执行释放（退后台信号若期间返回前台则清除）；③ 几何兼容性判断改为基于实际像素几何（`width`/`height` 与归一化 `Quad` 变换）而非仅比较 `geometryId`，仅修改实际打印物理尺寸不再误报裁剪或旋转不兼容；④ S14 版本详情弹窗以显式 `HistoryPreviewState` 区分加载中/成功/失败，运行期预览渲染失败时停止转圈、显示明确错误提示、禁用「切换到此版本」按钮并刷新历史列表使新检测到的损坏版本立即可安全清理。

## 2026-12-06 项目定位与个人使用规约调整

确认项目仅供开发者本人使用、不出售、不向他人提供、不公开发行；通用文档工具不按文档内容、类型或目的限制功能及 AI 后端。同步 AGENTS、README、需求、架构、模型管理及个人 APK 交付说明；公众发行及下游许可不再作为当前开发门禁，实际使用许可疑问、制品访问控制、固定签名、数据保护、CI、真实 HTP 验收和内部引擎版本追溯继续保留。同步清理面向特定行业的旧质量目标措辞，以原文档印刷内容和待擦除手写笔迹为通用验收对象；仅文档变更；不改变现行构建、依赖、代码、Room 或 UI，不声明 QNN 已接通或许可疑问已解决。Android 构建/真机验收不在本次范围。

## 2026-12-06 APK 交付回复链接规约补充

更新 `AGENTS.md` 与 `docs/PHASE_01_ACCEPTANCE.md`：明确每次产出 APK 后的最终回复必须包含实际 `versionName`/`versionCode` 以及对应 APK 直接下载链接（公开产物附未过期 Actions Artifact 直链；通过所有者私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 交付的受限个人构建附 Release 页面与 `.apk` 直接下载链接）。仅文档变更，不修改代码、Room、UI 或工作流，不运行 Android 构建。

## 2026-12-06 个人 QNN 变体与私有 Release 交付接入

基于 main `3ea090e`（零 Room Schema 变更，保持 v4；子模块 `external/engine` 保持固定候选提交 `fe36dce`）：

- **双 `runtime` Product Flavor**：`app/build.gradle.kts` 拆分为 `standard`（默认，CPU/模拟器回归、`arm64-v8a`+`x86_64`、未压缩 16 KiB 对齐）与 `qnn`（`matchingFallbacks += "qnnExperimental"`，仅 `arm64-v8a`，启用 `jniLibs.useLegacyPackaging = true`），两者共用 `applicationId = "com.kitsunescan"` 与固定签名证书以支持无缝覆盖安装；新增 `app/src/qnn/AndroidManifest.xml` 声明 `android:largeHeap="true"` 及可选厂商库 `libOpenCL.so` / `libcdsprpc.so`。
- **CI 自动递增版本号**：`app/build.gradle.kts` 支持 `-PciBuildNumber` / `-PciBuildAttempt` / `-PciGitSha`，CI 构建自动生成单调递增 `versionCode = 1 + run_number * 10 + (run_attempt - 1)` 与 `versionName = 0.1.0-dev+b<run_number>[.<attempt>].<7位SHA>`，本地默认构建保持不变。
- **自包含 QNN 构建、固定签名与私有 Release 交付**：`.github/workflows/android.yml` 保留原有 `standard` 的 `verify` + `sign-and-verify`（含 API 36 模拟器仪器测试与 Debug → Release → Debug 覆盖安装数据一致性验证）并授权当前开发分支；新增独立单 Job `qnn-verify-and-private-release`（按目标渠道 `private-release-app-qnn-main` / `private-release-app-qnn-dev` 串行化，绝不上传任何 QNN 公开 Artifact），在同仓 PR、主分支合并及手动触发时使用固定证书签名并通过 `scripts/private_release.py`（强校验私有仓库、单调 `versionCode` 防降级、先传资产后改说明、双 SHA 记录、缺失配置/非固定签名报错拦截）推送至 `sirarikako/KitsuneScan.PrivateReleases`（`app-qnn-dev` / `app-qnn-main`）。
- **验证与未验收事项**：`scripts/test_private_release.py` 本地单测全绿；`standard` 全量 CI + 模拟器覆盖安装及 `qnn` 编译/单测/Lint/16 KiB 宿主 ELF 校验/私有 Release 推送由 GitHub Actions 自动验证；真机实测确认 QNN 变体可识别 `Backend.NPU`，并暴露出旧版裸 ONNX 导入默认写死 `supportsHtp = false` 导致手选 NPU 报 `Requested backend NPU unavailable or incompatible with model` 的缺陷；本次已修正为通过 STRnet2 契约校验的本地导入模型默认允许运行时首块验证 HTP（零 Schema 变更，并增加一次性既有 `LOCAL_IMPORT` 行修复及 S20 单模型 NPU 开关），PR #23 已合入 `main`（`9ae84e6`）。开发者已在真机安装 `0.1.0-dev+b97.007beb8`（`vc971`，`kitsunescan-qnn-release.apk`）并确认 QNN HTP NPU 推理可用且既有数据保留。

## 2026-12-06 后续开发路线调整

阶段 01～03 代码开发完成后，先开展核心功能补完，再集中改善 UI、操作流程和品质。原阶段 04/05 剩余功能延期保留，Lab 的既有算法品质和性能实验可并行。核心功能补完的当前范围见下方设计及 [功能需求](REQUIREMENTS.md)。

阶段 01～03 已登记的实机、视觉、打印、QNN 及引擎 tag 验收按各专项记录。

## 2026-12-06 冻结并钉死 Lab 引擎基线 `engine-v1.0.0-rc1`

基于 main `9ae84e6`（已同步合并 `db66ceb`；零 Room Schema 变更，保持 v4；不修改业务代码、模型管理或 UI 布局）：

- **子模块固定到不可变冻结 tag**：`external/engine` 从候选提交 `fe36dce` 升级并钉死为 `KitsuneScan.Lab.Android` 不可变注释 tag `engine-v1.0.0-rc1`（提交 `0fd17d2`，档案 `external/engine/docs/releases/engine-v1.0.0-rc1.md`，Lab 引擎版本基线 `1.0.0-rc1`），隔离后续 Lab 实验迭代，避免影响主 App 稳定构建。
- **CI 强制校验冻结 tag 与档案**：`.github/workflows/android.yml` 在 `verify` 与并行的 `qnn-verify-and-private-release` 两个 Job 的 Gradle 构建前均新增 `git -C external/engine describe --tags --exact-match --match 'engine-v*'` 与 `external/engine/docs/releases/${engine_tag}.md` 存在性检查，防止误将主 App 指向未冻结分支提交或绕过 `verify` 提前发布至私有 Release；同时将 `push.branches` 与 `sign-and-verify` 授权分支切换为 `chore/pin-engine-v1.0.0-rc1`。
- **版本号显式区分运行变体**：`app/build.gradle.kts` 通过 `versionNameSuffix` 为 `standard` 与 `qnn` 变体分别追加 `-standard` / `-qnn`（CI 输出 `0.1.0-dev-standard+b<N>.<SHA>` 与 `0.1.0-dev-qnn+b<N>.<SHA>`），便于在「关于 KitsuneScan」直接核对当前安装变体，避免覆盖安装时混淆。
- **验证状态与未验收事项**：本环境无本地 Android SDK/真机，由 GitHub Actions 执行 `standard` 全量校验（构建/单测/Lint/API 36 模拟器回归与 Debug → Release → Debug 覆盖安装）及 `qnn` 编译/单测/Lint/16 KiB 宿主 ELF 校验/私有 Release 交付验证；前期真机实测已确认同源引擎的 QNN HTP 冒烟可用，正式 10 轮量化延迟/画质/内存基准及全量 UI/打印真机验收仍独立保留待执行。

## 跨仓功能协作与合并门禁调整

- 按 [架构](ARCHITECTURE.md#阶段-03-跨仓交付及主-app-集成契约)区分算法实验与功能协作。此前按冻结 tag 拦截开发构建的记录描述当时的流程。
- 功能协作由同仓 Lab PR 的 `Android Lab P0` 自动按精确 head SHA 检出并验证三项完整作业及 `pr-merge-compat`（无需手动 `workflow_dispatch`，后者保留为备用），主 App `verify_engine.py` 校验精确 checkout 证明并在 Lab PR 后续追加提交或合并后保持已验证候选有效。功能协作型 Lab PR 验收后以 Merge commit 合并以保留实测 SHA；正式合并仍由 `Formal engine for main` 校验 Lab `main` 可达的不可变注释 tag 与实机档案。
- 主仓 `android.yml` 清理已失效的 `chore/pin-engine-v1.0.0-rc1` 分支白名单，改为由同仓可信 `pull_request`、`main` `push` 与备用 `workflow_dispatch` 自动交付固定签名 Standard 与私有 QNN APK（Fork 严格隔离），消除重复 CI。新增 `scripts/upgrade_baseline.py` 自动识别 Room Schema 变更、自动查找并核验最新合规 `main` 固定签名基线（找不到时明确失败），且 `qnn-verify-and-private-release` 依赖 `sign-and-verify` 通过后才交付私有 QNN APK。
- PR #27 保持在原开发分支，待双仓规约 PR 合并及仓库保护规则配置后同步并验证；其 Room v4 基线参考为主仓 [v4 基线运行 47669372099](https://github.com/sirarikako/KitsuneScan/actions/runs/47669372099)（后续 CI 将按规则自动查找并核验最新合规 `main` 基线）。Lab 冻结、真实 NPU 和纸面验收以前述测试计划和实际证据为准。

## 核心功能补完详细设计

本批集中交付自由恢复笔刷和自由擦除笔刷。局部 AI 保留为 P1 暂缓需求，可调参数、模型重跑与拼接在后续单独设计。当前设计见 [功能需求](REQUIREMENTS.md#核心功能补完ai-结果的局部修整)、[S36](UI_DESIGN.md#s36-局部修整p1) 和 [图像流水线](IMAGE_PIPELINE.md#核心功能补完局部修整)。实施分两步。

1. Lab `:engine-android` 提供正式的单通道无损二值化参照和显式白底值，验证回映射、画质和内存。主 App 接入单页及批量整页结果的参照图和版本保存。
2. 主 App 实现 S11/S13 至 S36 的两支笔刷、对照手势、增量预览、撤销重做、物理尺寸继承及统一渲染，并执行 [专项验收](TEST_PLAN.md#核心功能补完专项验收)。

本次交付为设计文档。已检查链接、跨文档语义及改动范围。引擎接口、Android 实现、模拟器及真机验收待开发后开展。

### PR26 功能实现

- Lab PR #16（已验收候选提交 [438a383](https://github.com/sirarikako/KitsuneScan.Lab.Android/commit/438a383e71053a0505781a5851490f8e6980dd94)，经 Merge commit `f6aae10` 合入 Lab `main`）提供实际阈值输出的 KBR1 紧凑参照、显式白底值和半像素回映射，已随 PR #19 归档并冻结为不可变注释 tag `engine-v1.0.0-rc2`（[594a1f8](https://github.com/sirarikako/KitsuneScan.Lab.Android/commit/594a1f83f9a07c792bd1d96660fb528309592115)，验收档案 [docs/releases/engine-v1.0.0-rc2.md](https://github.com/sirarikako/KitsuneScan.Lab.Android/blob/engine-v1.0.0-rc2/docs/releases/engine-v1.0.0-rc2.md)）。
- Android 实现 S36 的恢复与擦除、S11 和 S13 入口、会话内撤销重做、对照手势和局部预览。无新增笔迹时禁用确认。单页及批量随 AI 基图保存参照与白底值，导出、打印和历史通过统一渲染读取。Room v4→v5 保留矩形遮罩格式，物理尺寸派生继承笔迹与参照。
- 自动验证（[Run 47741576590](https://github.com/sirarikako/KitsuneScan/actions/runs/47741576590)）：通过 `Engine integration provenance`、Standard 单测/Lint/16 KiB/API 36 仪器测试（含单页/批量参照绑定、S36 笔刷与旧结果兼容）、自动 Room `v4 -> v5` 跨版本覆盖安装测试（基线为 `main` [Run 47737623206](https://github.com/sirarikako/KitsuneScan/actions/runs/47737623206) / `4e6fbc3` / `vc1111`）及 QNN ARM64/16 KiB 与私有 Release 交付；`gradle.properties` 调升守护进程堆上限至 `-Xmx4096m` 以保障 QNN Release 打包。
- 真机验收与合并状态：所有者于 2026-12-06 使用 PR #27 固定签名候选包（`0.1.0-dev-qnn+b113.ef9618d` / `vc1131`）完成真机验收并确认通过；主仓 PR #27 已将 `external/engine` 改钉至正式 tag `engine-v1.0.0-rc2`（`594a1f8`），待 `Formal engine for main` 与完整 CI 通过后提交最终合并确认。10 轮 OpenCV 4.12 性能量化基准按需另行安排。


### S06 裁剪与拉正交互

- 设计与 Android 实现覆盖固定五工具栏、页内面板、扩展角点手势与放大镜，以及基于高质量底图的实时拉正。U04 对应 S06 原型、Compose 交互回归及正式几何坐标比对已同步。
- CI 与固定签名 APK 以本次 PR 的 Android 工作流为准。S25 图像/PDF 帧时间，以及 360/412dp、主题、字体缩放和放大镜可读性的视觉验收待实机确认。

- PR #38 非破坏性裁剪：Android 实现完整 L0 缓存、保存选区重入、完整方向 L0 四点透视与独立刚体拉正参考、旋转/翻转/校正及独立撤销、重做、恢复原始范围按钮；等效几何不新增版本，真实变化确认后解除 L2/L3 关联并保留 L4。真机指摘修正：删除整图透视反投影和回退横幅，透视与比例互斥、拉正/透视双向模式转换；统一底栏高亮与向下折角收起图标。追加多轮透视、极端梯形、历史、保存重入、矩形切换、正式 L1 全像素和坐标回归，及设计/资源同步；真机复测核心体验正常后，修正恢复原始范围确认依据为当前源边界及实时四点，确认守卫先于快速路径，补充矩形切回恢复 PDF 物理尺寸及新梯形确认/撤销回归；保持 Room 与 Lab 不变。CI、固定签名 APK、S25 真机交互及打印精度以本 PR 最终验证为准，尚未完成验收。

### S13／S36 对照与局部修整改进

- Android 已实现分辨率预览连同当前笔迹分块原子发布、实时笔刷放大镜、共用对照分段控件及安全区底部面板。S13 在返回或重新处理前确认丢弃，保留从 S31／S36 返回时的候选和视口。
- 增加完整帧与过期任务发布测试、候选返回及笔刷手势回归。API 36 自动化使用合成测试页，记录 CI 运行结果和截图，真机 1200 万像素预览性能、画质及个人 QNN 验收另行记录。
- PR #36 第二轮真机反馈已更新 S36 的独立比较手柄、固定镜面、顶栏原图预览、只读工具状态、确认与橡皮擦图标及 Snackbar 布局。触控回归涵盖拖动边缘、高清切换、临时预览与放大镜像素。现有截图与候选验证由该 PR 的 Android CI 产出，第二轮真机复验单独记录。
- PR #36 已实现 S13／S36 共用二维比较手柄（水平、垂直、斜向与边缘找回），并在两页间共享缩放、平移、分隔比例和手柄位置，返回 S13 时保留其 Tab。
- 本轮设计与 Android 实现已同步：S36 放大镜移至顶部安全区下方水平居中，覆盖禁用的顶栏与分段控件并增加黑白双层外框；无障碍开启常驻原图时高亮。S13 四模式共用窗格平移裁剪，画布与手柄手势互斥。回归覆盖放大镜位置、实时像素和大幅平移后的手柄与视口往返。自动验证与固定签名候选以 PR #36 最新提交的 CI 为准，真机复验待进行。


### 扫描/拍照完成后去手写分流

- 设计：S02/S03/S04/S05，按本次成功新增页数选择单页编辑或批量选择，初版由扫描和相机成功触发，不修改 Room、引擎或签名。
- Android：新增页 ID 由导入事务返回，等待 Room 文档/页流后一次性路由，单页面板绑定编辑会话；批量面板恢复时不得将尚未加载的选择扩大为全页。
- 自动验证：新增合成图片/PDF、部分失败、单页/多页、重建及选择范围测试；本环境无本地 Android SDK，待 CI 验证及截图。
- 真机验收：待用户确认（2 档），不得提前合并。

## 画质预设 PR 1（正式冻结 `engine-v1.0.0-rc3`）

- 基线 main `bcdbf9e2bb0e1f908984059fb21b8d86f8863630`，经 Lab PR #26 候选 `4179c825e749194cbbf005cceaf83b6818d9accd`（Lab Run 48274219923 全绿）与主 App PR #45 CI Run 48289261591（8/8 通过，`0.1.0-dev-qnn+b203.1b9fd7e` / `vc2031`）完成 S25 ARM64 真机联合验收；Lab PR #26 已通过 Merge commit `d544efefd764a6b375562f7361f12300abcc3c4a` 合入 Lab `main` 并冻结不可变注释 tag `engine-v1.0.0-rc3`（验收档案 `docs/releases/engine-v1.0.0-rc3.md`）。
- Android：三预设、S18 独立全参数配置、S11 共享模式及本次覆盖、自动倍率/网格换算、一次性推理和任务参数持久化；Room v5、签名、发布及 CI 流程不变。S13 免重推理快照与彩笔留待后续阶段。
- 本提交将 `external/engine` 正式切换至不可变冻结 tag `engine-v1.0.0-rc3`（`d544efefd764a6b375562f7361f12300abcc3c4a`，引擎代码与实测候选等价），待最终 CI 与 `Formal engine for main` 全绿后合入 `main`。

## S13 免重新推理与二值图比较（PR 2）

- 设计：正式单页快照、S13 三模式与阈值/高级调整、KBR1 参考切换、L2 重合成与 L3 无损协同。
- Android：候选实现与 JVM／API 36 回归测试已提交；引擎 rc3、Room v5、批量一次性处理与 CI/签名保持不变。
- 验证：以本 PR 精确 head 的 Required verification 与 Formal engine for main 实际结果为准。S25 QNN 真机、画质、200% 字体/窄屏视觉及内存峰值需单独实测确认；未宣称验收完成。

## ML Kit 扫描模式可配置化

S17 增加模式单选及功能说明，默认 FULL（含既有用户），独立 SharedPreferences 保存，下次启动 S02 生效；统一首页/追加/重试构建 JPEG 扫描配置。补 JVM 与 instrumentation 测试；CI、固定签名 APK 及真机验收以实际结果为准，尚未验收。引擎及 Room 不变。

## 去手写流程简化与可选二值化（正式冻结 `engine-v1.0.0-rc4`）

- 设计：S11 固定平衡、二值化开关；自动扫描/拍照独立临时选择，手动共享记忆；S13 移除调参与二值基准，只保留比较和修整/应用；S18 三预设保留，仅平衡生效并一次性迁移新默认。
- Android：经 Lab PR #29 候选 `355783a3e19ae76745fd435f067d8cc24059da19`（Lab Run 48509616081 全绿）与主 App PR #48 CI Run 48515884904（8/8 通过，`0.1.0-dev-qnn+b213.45a2134` / `vc2131`）完成所有者 ARM64 真机联合验收；Lab PR #29 已通过 Merge commit `951f13423c62e58fe30bc2a6647995f6de6ab80d` 合入 Lab `main` 并冻结不可变注释 tag `engine-v1.0.0-rc4`（验收档案 `docs/releases/engine-v1.0.0-rc4.md`）。正式 API，不引入实验 opt-in；RGB 结果二值参照和白底均为空，Room v5 不变，单页不保留 Float32 快照。
- 验证：本提交将 `external/engine` 正式切换至不可变冻结 tag `engine-v1.0.0-rc4`（`951f13423c62e58fe30bc2a6647995f6de6ab80d`，引擎代码与实测候选等价），待最终 `Required verification` 与 `Formal engine for main` 全绿后合入 `main`。

## 外部文档接收与统一导入

- Android 已接入系统分享与打开方式，按请求隔离暂存及恢复。所有正常入口复用 S11 单页/批量分流及本次二值化选择。Room 结构、引擎和签名配置沿用现有版本。
- 自动验证以对应 Draft PR 的精确提交结果为准。第三方来源 App、局部修整和系统打印交互的真机验收待进行。

## 单页编辑工作区与动效（W0–W6）

- 设计与测试契约、各阶段独立提交及固定签名检查点记录在 [PR #51](https://github.com/sirarikako/KitsuneScan/pull/51)。Android 已接管 S05–S08、S11–S13 与 S36。当时 S14 历史及 S31 区域恢复保留独立子流程。
- 统一编辑会话、画布测量和对齐坐标。保留高分辨率观察位置、待确认裁剪和临时笔迹的配置变化恢复。自动 S11 设置往返保留本次选择，AI 候选和存储失败按当前会话处理，外部导入在安全退出后按队列继续。
- 自动验证包括状态与事务、陈旧预览和资源退役、实际提交结果的可控动效时钟、外部分享和导入，以及 API 36 模拟器的 360dp、横屏、200% 字体、深色和英文截图。W6 的截图产物同时采样合成 1800×2400 图的交互就绪耗时、进程 PSS 和主窗口帧时间。采样包含仪器测试及截图开销，仅作模拟器基线。各项实际 CI 结果及最终 APK 由同一 PR 记录，S25 真机视觉、帧时间、峰值 PSS 及真实 AI 验收待用户完成。
- PR #51 Review 修正覆盖 S36 顶栏和退出弹窗的最新笔迹门禁，以及 S05 草稿已写入后的退出与预览重试。仪器回归用可控渲染暂停和故障注入覆盖配置重建、分块和高清交接、快照/位图读取错误与数据库事务。最终 CI、固定签名 APK 和 S25 验收结果在同一 PR 核对。

### W7 S25 视觉连续性反馈

- 持久工作区宿主协调跨模式的顶栏、完整底栏和画布。裁剪依据来源真实绘制矩形进行正反向交接，局部修整先继承实际画面，再准备可操作资源。阶段截图和效果复测以 [PR #51](https://github.com/sirarikako/KitsuneScan/pull/51) 的最终提交与固定签名制品为准。


### W8 画布连续性与动画精修

- 普通编辑、比较与修整按同一 L1 矩阵绘制，正式内容原位接管。裁剪准备提示独立计时。裁剪回程按取消或正式应用选择对应的几何映射，中断以实际可见的图层重新定位。
- 普通高清、裁剪、比较高清与笔刷位图发布后由绘制帧持有强引用，帧退役后可回收。可主动退役的比较位图通过宿主共享读借用，直到最后一个显示帧释放。正式笔刷资源及提交门禁仍由当前修整会话管理。
- 阶段证据、CI、固定签名 APK 与 S25 复测状态记录于 [PR #51](https://github.com/sirarikako/KitsuneScan/pull/51)。
## 分享前置、相册与多选工具栏

- 设计完成。S01/S04 顶栏统一选择规则，操作进入底栏。S37 定义已提交页范围、PDF 预设、逐页 PNG、相册取消和 S09 交接。
- Android 已接入分享面板、系统 chooser、MediaStore 发布和恢复清理、文档四等分工具栏及首页双段过渡。
- 自动验证与固定签名制品见本次 PR 的对应提交及 Actions；真机视觉、导航模式和动效验收待完成。

## S31 退役与历史遮罩兼容

- 设计已确认，保留 S31 废止编号。上文阶段 03-3 等为当时的实施记录。
- Android 已删除矩形编辑器、S11/S13 入口及候选矩形状态。S36 负责局部修整。历史矩形仍参与预览、版本切换、打印与导出。Room v5 与引擎引用不变。关闭二值化后从几何原图恢复留待后续实现。
- CI、API 36 模拟器截图及固定签名制品以本次 PR 最终提交为准。真机覆盖安装、真实 AI 和打印验收待完成。

## 预处理与通用局部修整

Android 端已接入共享预处理、单页和批量选择、Room v6 以及 S36 的 KBR1、RGB、几何原图三种来源。S31 仍废止。

- 2026-12-12，所有者确认 [主 App #56](https://github.com/sirarikako/KitsuneScan/pull/56) 联合真机验收完成。[固定签名候选 vc2851](https://github.com/sirarikako/KitsuneScan/actions/runs/48988674224) 对应 `facfd2c3ab7ff5031411fa17a508fbe83f53de3f`，通过 Room v5 → v6 覆盖安装和四分片 API 36 验证。
- [Lab #35 候选](https://github.com/sirarikako/KitsuneScan.Lab.Android/actions/runs/48985147370) `7ffe8c8e5d789be1b2a774729a3a870d48c75031` 经 [#36 补录验收](https://github.com/sirarikako/KitsuneScan.Lab.Android/pull/36) 和冻结前等价校验，已冻结为 `engine-v1.0.0-rc5`。主 App 固定引用该 tag 对应的 `4e08038e794ebd4a0a8c3ccf407dbc439ad7bac5`，引擎构建输入仅默认版本字符串变化。

## 编辑器与批量去手写（[PR #57](https://github.com/sirarikako/KitsuneScan/pull/57)）

- 设计与 Android 实现已同步。S08 点击缩略图选滤镜，S11 突出纸面模式选择，S12 修正跨页进度回跳，S13 默认显示结果并在应用时保存。S36 默认使用 5% 擦除笔刷，双放大镜随笔心避让，高清 KBR1 输入按可见区域解码。保色增强黑点出厂值为 0.40，保留已有设置。
- 自动验证通过。[Android #297（固定签名 vc2971）](https://github.com/sirarikako/KitsuneScan/actions/runs/49051019774) 完成 API 36 四分片回归、覆盖安装及 Standard 与私有 QNN 交付，[正式引擎检查](https://github.com/sirarikako/KitsuneScan/actions/runs/49051081099)通过。Room v6 与 `engine-v1.0.0-rc5` 不变。
- 2026-12-13，所有者确认 `1cb8c7697404fb589c2c444a48925ae14c1c808b` 的真机验收与独立 Review 均已通过，包含 S36 高清输入放大镜的细白缝修复。

## 文档详情页预览与排序（[PR #59](https://github.com/sirarikako/KitsuneScan/pull/59)）

- S04 设计与 Android 实现已同步。整张预览长按拖动，跨行实时让位，边缘自动滚动。取消或写入失败时恢复页序并保留选择和视口，松手后再次排序须重新长按。多选框无额外底色。
- [Android #299](https://github.com/sirarikako/KitsuneScan/actions/runs/49052299093) 通过 API 36 四分片、16 页跨行取消和拒写回归、覆盖安装及固定签名交付（Standard vc2991、QNN vc2992）。[正式引擎检查](https://github.com/sirarikako/KitsuneScan/actions/runs/49052299089)通过。
- 2026-12-13，所有者确认 `819f8b4d53529cdb4f7cd2c5b72b996279b268bd` 真机验收和独立 Review 通过。随后同步包含 #60 和 #57 的 main，保留系统分享选择器修复及编辑器与批量去手写改动。

## 打印布局与校准（[PR #58](https://github.com/sirarikako/KitsuneScan/pull/58)）

- S10 简化常用设置，按需显示尺寸、位置和边距，适配软键盘及大字体。系统打印匹配 Android 标准纸型和公制取整值，保留方向、严格尺寸和打印机最小边距检查。S30 可从设置独立进入。
- [Android #300（固定签名 vc3001）](https://github.com/sirarikako/KitsuneScan/actions/runs/49056062055) 完成 API 36 四分片回归、覆盖安装及 Standard 与私有 QNN 交付，[正式引擎检查](https://github.com/sirarikako/KitsuneScan/actions/runs/49056062027)通过。Room v6 与 `engine-v1.0.0-rc5` 不变。
- 2026-12-13，所有者确认 `abd3e463bbfbbec3dd5e3082dd06fce4f5b83d9a` 的真机验收和独立 Review 通过。P2 校准临时恢复边距与 P3 安全区 115 mm 临界值精度问题均已修复并复核。本次未记录打印机实测误差数值。
- 随后同步包含 #60、#57、#59 的 main，保留分享选择器修复、编辑器与批量去手写改动、文档预览与排序功能。

## P1-A 文档详情进入单页编辑器（[PR #65](https://github.com/sirarikako/KitsuneScan/pull/65)）

- 设计与 Android 实现已同步。S04 点按已绘制的缩略图时立即进入 S05，经草稿事务确认身份后借用缩略图，在同一 8dp Fit 矩形内由正式预览接管。此阶段覆盖 S04 点按进入 S05。
- [Android #337](https://github.com/sirarikako/KitsuneScan/actions/runs/49239396196) 通过 API 36 四分片回归、固定签名覆盖安装及 Standard 与私有 QNN 交付。[正式引擎检查](https://github.com/sirarikako/KitsuneScan/actions/runs/49239396195)通过。
- 2026-12-14，所有者确认分支 `ui/p1-a-thumbnail-handoff` 的 `b77a96ea3bf37e297b48f9db8208f5b1bf714706`（固定签名 `versionCode 3371`）真机验收通过，独立代码 Review 已完成并批准合并。
- 已知边界：草稿事务完成身份校验前，画布理论上可能短暂显示中性背景，保留身份校验；快速加载测试尚未严格验证 250ms 内进度圈全程不出现；首次画布绘制采样可能混用局部坐标与根布局坐标。这三项作为验收记录保留。

## P1-B S05 主工作区内部翻页（[PR #66](https://github.com/sirarikako/KitsuneScan/pull/66)）

- 设计与 Android 实现已同步。S05 继续逐页关闭和建立草稿会话，界面可暂存上一页最后绘制的图片及对应页码。目标正式预览按自身几何直接接管。250ms 延迟提示、失败重试和配置重建均纳入自动化验证。
- 2026-12-14，所有者确认 `a6c857e6a556a1c61386e167af0f7e36fafb50f6`（versionCode `3441`）通过真机视觉和交互验收。[Android #344](https://github.com/sirarikako/KitsuneScan/actions/runs/49260320898) 已通过完整 CI、固定签名覆盖安装和 Standard／私有 QNN 交付。
- Review 修正覆盖三项问题。R1 校验实际绘制帧与当前正式预览及草稿修订的对应关系，保留有效的高清帧借用。R2 在工作区过渡完成后释放旧工具栏闭包和退役访问的画面引用。R3 使用受控时钟验证 250 ms 提示规则，保留实际翻页耗时和逐次绘制记录。
- 2026-12-14，所有者确认 `7ceebf888cd83aa1dd9c127077b106974d9ef66f`（versionCode `3471`）通过独立差分 Review，R1–R3 均已修正。两个版本的四张翻页 CI 截图经独立 SHA-256 比较完全一致，沿用 versionCode `3441` 的真机验收结论。
- [Android #347](https://github.com/sirarikako/KitsuneScan/actions/runs/49296778694) 通过构建、单元测试、Lint、API 36 四分片（291 项通过）、Standard 固定签名覆盖安装、Standard 与私有 QNN 交付及 Required verification。[正式引擎门禁](https://github.com/sirarikako/KitsuneScan/actions/runs/49296778781)通过。[翻页截图与绘制记录](https://github.com/sirarikako/KitsuneScan/actions/runs/49296778694/artifacts/16757941164)记录了正常翻页和受控慢加载的自动化结果。


## P1-C1 S04 进入 S05 后的加载期返回（[PR #67](https://github.com/sirarikako/KitsuneScan/pull/67)）

- Android 实现覆盖 S04 返回监听交接，区分草稿身份确认和初次预览。顶栏与系统返回共用当前会话的退出保护，已知无修改的草稿经事务清理，恢复草稿使用原有确认弹窗。已接收的返回无需等待正式位图。
- 加入真实详情入口与编辑器的异步门控回归。CI、独立 Review 和大图真机验收以本阶段 PR 记录为准。
- 所有者确认 `28f370352f3fb96773fa12622ec646821d30302a`（versionCode `3521`）的加载期返回与实际交互通过真机验收。[Android #352](https://github.com/sirarikako/KitsuneScan/actions/runs/49420063478) 通过完整 CI 与固定签名交付。
- Review 修正保留提前退出的合法关闭帧，覆盖 SNAPSHOT／BITMAP 阶段、合法或不可用缩略图，以及中断预览后保存／放弃事务失败的恢复。修正后的提交等待独立差分 Review。

## P1-C2 S04 网格返回定位

基线 503ae6925c9ff0aad4e5274c0d212dcee2cec5cf。采用文档隔离的轻量视口快照与首次有效页面列表初始化网格状态，不保留后台详情组合，不修改缩略图或编辑事务。核心基准 e438452bc2f362eb440531d1c9dfd1fe433d17c0 的 Android CI #355（49461375226）及 Engine merge gate 已通过，固定签名 Standard 和私有 QNN 交付成功。独立 Review 后分离滚动锚点与实际可视范围，补充真实网格连续观测、行间距、延迟/重复 Room 发布、真实空文档、正式版本元数据与缩略图刷新和实际列数变化测试，合并重复设计说明。修正后的完整 CI、视觉产物、固定签名交付及独立差分 Review、真机验收待确认；不宣称新增测试或全部边界已通过。

## 打印 2 合 1 / 4 合 1 与比例报错优化

- 设计文档（`REQUIREMENTS.md`、`PRINT_DESIGN.md`、`UI_DESIGN.md`、`TEST_PLAN.md`）与 Android 实现同步。PR #87（方向匹配与逐页比例报错提示）已通过 CI 并合并（`73a9065`）；单页原件等比排版及未知尺寸页确认后适合纸张、拼版可信原件尺寸 0.5%–5% 比例校正、指定尺寸默认长边/宽/高逐页推导及 2 合 1 / 4 合 1 拼版合并在 PR #89 交付，不涉及 Room Schema 与 Native 引擎变动。
- 2026-12-19 审查与真机反馈修正：修复 N-up 多格校正提示汇总与 ±5%/±0.5% 浮点容差边界（`2c1b407`）；新增纯 Kotlin 流式 PDF 1.4 写入器 `StreamingPdfWriter` 移除 120 MP 整批硬上限并修正页码规则（`4e6fa0a`）；第三次 Review 后将 `StreamingPdfWriter` 纸张 `MediaBox`/背景及坐标系改为 4 位小数浮点 pt（`Locale.ROOT`，数字精度远优于 0.001 mm，不影响校准页与 S38），并在 `ScanPrintAdapter` 中经 `SelectedPrintPages` 保留筛选前逻辑页索引映射（`014d47f`）；随后按真机反馈新增统一 M3 模态进度对话框 `OutputProgressDialog` 与 ViewModel 作用域 `OutputExportController`（覆盖导出 PDF/PNG/ZIP、分享准备、相册保存、校准页 PDF 及安全 SAF 复制，300 ms 延迟显示、单调计时、固定「取消」按钮、返回取消、遮罩不关闭、等待清理完成），并新增仅 Debug 启用（`src/debug` vs `src/release` 空实现）的 `KitsunePrintPerf` 打印性能诊断（未改变既有 `changed` 行为或引入 PDF 缓存）。
- PR #89 的 Android CI #455（`df2672c`，固定签名版本 4551）通过，用户确认真机验收通过。单页原件按原件范围等比排版，缺少尺寸的页面在输出前按批次确认。
- 27 页真机打印日志中，改用 Deflate 级别 1 后首次写入从 32.041 秒降至 7.354 秒，PDF 体积增加约 11.9%，两次写入均未见重复渲染。日志不包含系统预览显示耗时或纸面精度量测结果。
