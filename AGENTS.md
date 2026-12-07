# 开发约束

## 项目定位与许可边界

KitsuneScan 是仅供开发者本人使用的通用 Android 文档扫描及图像处理工具，不出售、不向他人提供、不公开发行、不以应用商店上架为目标。扫描、裁剪、透视校正、去手写、图像复原、PDF 导入导出和打印均为通用能力，不绑定教育、办公或其他行业。App 不判断使用者的实际目的，不因输入文档内容、类型或用途实施用途识别、内容审查或功能/AI 后端限制；正常图像处理、技术兼容性检查和外部 AI 上传确认不受此约束。开发者及实际使用者仍须遵守适用的第三方许可，通用工具定位、离线和个人使用均不构成许可豁免。

- 以实际个人需求、本人设备和维护成本确定范围，不为假设的公众用户、商业发行、下游再许可或应用商店上架引入功能、认证或开发门禁。开发与基准测试在适用许可允许范围内进行；实际个人使用的许可疑问独立记录，不擅自宣称已获授权。
- Standard 保留为 CPU/模拟器验证基线；NPU 是个人使用目标，不以公众发行许可为开发前提。QNN 构建与使用仍须有适用许可依据，保留实际制品的版权及 NOTICE；未经确认不得向他人提供受限运行时、权重或含这些组件的 APK（包括公开 Actions Artifact）。主 App 通过 `runtime` Product Flavor 隔离 `standard`（公开 CI/模拟器）与 `qnn`（个人 ARM64 构建），`qnn` 固定签名 APK 仅通过所有者私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 的 Release（`app-qnn-main` / `app-qnn-dev`）交付。
- 固定签名、覆盖安装、数据保护、CI、真机验收及引擎版本追溯继续保留；Release 构建类型、内部验收 tag 与 APK 交付不等于公开发行。

## Git 与任务范围

- 开始前保留工作区已有改动，获取最新远程 main、开放 PR 和分支。检查没有 PR 的开发分支；结合 PR 合并状态、提交祖先及实际改动判断 Squash Merge 或 Rebase Merge，不能仅凭原提交 SHA 缺失认定仍未合并。
- 报告相关未合并工作的 PR 或分支、改动、依赖、冲突与覆盖安装风险，尤其核对 Room 版本及结构、应用标识、签名和版本号。无法读取远程状态时标明未完成检查；有相关风险先报告并协调，用户已确认的事项不因模型或会话切换重复询问。
- 无相关风险时从最新已确认的 main 开独立分支并提交 PR。开发及 Review 仅处理本次范围，不擅自改变阶段、基线或既定设计，不进行无关重构、依赖升级，不合并他人工作、不删除分支，未经授权不合并 PR、发布 Release 或改变公开性。

## 规范与 UI

- V0.2 设计以 docs 各专题为准，维护所属文档作为唯一来源。需求、设计或数据契约的已确认变更与必要的交叉引用和验收在同一 PR 随代码同步。纯内部重构无需修改设计。历史截图、废弃实现及被替换的原型仅供追溯，不重复维护 HTML 设计副本。工具链与本地构建命令集中在 [README.md](README.md)，实际验收证据记入[实施进度](docs/IMPLEMENTATION_PROGRESS.md)。
- 保持 Material 3、Compose 和 Edge-to-Edge。优先复用 KitsuneScan 主题语义颜色、公共组件及集中维护的间距、圆角、文字层级与动效。公共样式改动要检查受影响页面与状态的一致性，并保留专业编辑器的中性画布、手势和操作行为。
- UI PR 对照 [UI_DESIGN.md](docs/UI_DESIGN.md) 的 Sxx 原型、组件尺寸和 Uxx 验收规则。偏离基线须先确认，经确认的设计与代码在同一 PR 同步；不能按代码反向追认设计。提供受影响页面截图或说明无法截图的原因。静态检查、模拟器交互和真机视觉验收分别报告，涉及主题、字体、窄屏或手势时按受影响场景验证。

## 测试、数据与交付

- 遵循[测试计划](docs/TEST_PLAN.md)，覆盖新行为、异常和回归。每个 PR 更新实施进度，列出检查、报告与未验收事项，分别记录设计完成、Android 实现、CI 验证及真机验收。不得以模拟结果代替真实 AI、实机 NPU 或打印精度验收。
- Room 变更按测试计划保存已发布 Schema、提供显式迁移并验证真实覆盖安装的数据一致性。不得破坏基准文件或已提交文档版本，不得通过清空数据库、破坏性迁移或卸载重装解决兼容问题。
- Android 开发、功能变更和修正原则上在合并前交付当前开发分支的固定签名 Release 和 Debug APK，供代码 Review 及必要的真机确认，再由用户确认合并。同仓 Android PR 自动完成固定签名 Standard 与私有 QNN 交付（含 Room Schema 变更时的自动跨版本覆盖验证），无需手动修改 CI 分支白名单，沿用现有 Secret；`workflow_dispatch` 保留为备用方式（细则见[固定签名 APK 交付](docs/PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)）。纯文档改动仅执行必要文档检查。
- Android 任务的最终回复提供当前分支、完整提交 SHA、实际 `versionName`/`versionCode`、CI 结果及实际 Actions 运行详情，分别记录自动验证和真机验收状态，并必须附上本次验证通过的 APK 下载链接（Release 优先、Debug 随附）：公开产物附未过期 Artifact 直接下载链接（`https://github.com/sirarikako/KitsuneScan/actions/runs/<run_id>/artifacts/<artifact_id>`）；通过私有 Release 交付的受限个人构建（如未来个人 QNN 变体，目标仓 `sirarikako/KitsuneScan.PrivateReleases`）附对应 Release 页面及 `.apk` 直接下载链接（`https://github.com/sirarikako/KitsuneScan.PrivateReleases/releases/tag/<tag>` 与 `.../releases/download/<tag>/<filename>`）。交付条件及无法交付时的记录方式见[固定签名 APK 交付](docs/PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)。

## 跨仓协作与隐私

- Lab 和主 App 不重复维护算法；Native 引擎升级按[架构](docs/ARCHITECTURE.md)、[图像流水线](docs/IMAGE_PIPELINE.md)及[模型管理](docs/MODEL_MANAGEMENT.md)记录版本、制品来源和实机验收，遵循双仓协作契约。
- 算法实验型原则上先在 Lab 专项真机验收并冻结。接口、辅助输出和联合验收走功能协作型：同仓 Lab PR 的 `Android Lab P0` 自动按精确 head SHA 检出并验证候选与合并兼容性（`workflow_dispatch` 保留为备用），主 App 开发分支即可固定引用该 SHA 并交付固定签名 Standard 与私有 QNN；已验证候选不因 Lab PR 后续追加提交而无故失效。主 App 真机证据可用于引擎验收，项目按实际影响选择；真机验收后功能协作型 Lab PR 须以 Merge commit 合并以保留实测 SHA。
- 合并主 App PR 前必须通过 `Formal engine for main`；候选集成 CI 和固定签名交付只证明开发验证。合并、正式引擎 tag 和对外发布须经所有者确认。
- 不提交 API 凭据、签名私钥、个人扫描素材、第三方模型或 SDK 二进制（不在源码仓库分发）。测试资料、外部 AI 与日志遵循原有隐私要求，品质和打印精度按[测试计划](docs/TEST_PLAN.md)及[打印设计](docs/PRINT_DESIGN.md)验收。
