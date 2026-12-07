# 开发约束

## 项目定位与许可边界

KitsuneScan 是仅供开发者本人使用的通用 Android 文档扫描及图像处理工具，不出售、不向他人提供、不公开发行、不以应用商店上架为目标。扫描、裁剪、透视校正、去手写、图像复原、PDF 导入导出和打印均为通用能力，不绑定教育、办公或其他行业。App 不判断使用者的实际目的，不因输入文档内容、类型或用途实施用途识别、内容审查或功能/AI 后端限制；正常图像处理、技术兼容性检查和外部 AI 上传确认不受此约束。开发者及实际使用者仍须遵守适用的第三方许可，通用工具定位、离线和个人使用均不构成许可豁免。

- 以实际个人需求、本人设备和维护成本确定范围，不为假设的公众用户、商业发行、下游再许可或应用商店上架引入功能、认证或开发门禁。开发与基准测试在适用许可允许范围内进行；实际个人使用的许可疑问独立记录，不擅自宣称已获授权。
- Standard 保留为 CPU/模拟器验证基线；NPU 是个人使用目标，不以公众发行许可为开发前提。QNN 构建与使用仍须有适用许可依据，保留实际制品的版权及 NOTICE；未经确认不得向他人提供受限运行时、权重或含这些组件的 APK（包括公开 Actions Artifact）。主 App 通过 `runtime` Product Flavor 隔离 `standard`（公开 CI/模拟器）与 `qnn`（个人 ARM64 构建），`qnn` 固定签名 APK 仅通过所有者私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 的 Release（`app-qnn-main` / `app-qnn-pr-<PR号>`）交付。
- 固定签名、覆盖安装、数据保护、CI、真机验收及引擎版本追溯继续保留；Release 构建类型、内部验收 tag 与 APK 交付不等于公开发行。

## Git 与任务范围

- 开始前保留工作区已有改动，获取最新远程 main、开放 PR 和分支。检查没有 PR 的开发分支；结合 PR 合并状态、提交祖先及实际改动判断 Squash Merge 或 Rebase Merge，不能仅凭原提交 SHA 缺失认定仍未合并。
- 报告相关未合并工作的 PR 或分支、改动、依赖、冲突与覆盖安装风险，尤其核对 Room 版本及结构、应用标识、签名和版本号。无法读取远程状态时标明未完成检查；有相关风险先报告并协调，用户已确认的事项不因模型或会话切换重复询问。
- 无相关风险时从最新已确认的 main 开独立分支并提交 PR。开发及 Review 仅处理本次范围，不擅自改变阶段、基线或既定设计，不进行无关重构、依赖升级，不合并他人工作、不擅自删除未合并分支或改变仓库公开性。仓库开启合并后自动删除已合并 PR 分支（`Automatically delete head branches`），主仓 `main` Ruleset 必需通过 `Required verification` 与独立的 `Formal engine for main`。
- **三档承认与合并机制**（通用原则：用户已明确承认的事项，不因进入下一开发阶段、切换 AI、创建新 PR 或重跑 CI 而再次要求承认，除非超出已批准范围）：
  1. **1 档（全自动）**：文档同步、测试补充、纯内部重构、不改 UI 视觉/Room 结构/引擎行为的明确小 Bug 或常规 CI 修复。用户提出明确要求后，开发、Review、范围内修复、CI 与合并自动完成，不二次请示。
  2. **2 档（一次验收完结）**：新功能、UI 视觉及操作变更、Room 结构变更、模型及算法改动。完成开发并交付 APK 或截图、用户确认一次（如“验收通过，继续”）后，自动执行后续冻结、引用更新、最终 CI、差分 Review 与合并。
  3. **3 档（特别承认）**：固定签名与私钥流程、隐私/私有分发边界、第三方许可声明、`AGENTS.md` 与 GitHub Ruleset/合并门禁变更、以及任何超出既定范围或对外发布变更，须明确人工授权。
- **Auto-merge 与差分 Review 规则**：
  - 独立 Review 绑定具体 head SHA；首次提交检查完整变更，后续按变更性质做差分 Review（Review 修复查修复点及回归面、纯更新已验收冻结引擎 tag 且运行时代码一致查版本与代码一致性、同步 `main` 查合并差异与冲突）。如发生验收失败、超范围修改或实测代码实质变化，暂停自动合并。
  - Review 与必要验收完成前**严禁**开启 GitHub `Auto-merge`；CI 已全绿且 Review/验收已通过时优先核对 SHA 直接 `gh pr merge`；仅在 Review/验收已完成、只差最终 CI 跑完时开启 `gh pr merge --auto`。开启 `--auto` 后不得继续推送提交，如需追加提交须先取消 `--auto` 并补做差分 Review。

## 规范与 UI

- V0.2 设计以 docs 各专题为准，维护所属文档作为唯一来源。需求、设计或数据契约的已确认变更与必要的交叉引用和验收在同一 PR 随代码同步。纯内部重构无需修改设计。历史截图、废弃实现及被替换的原型仅供追溯，不重复维护 HTML 设计副本。工具链与本地构建命令集中在 [README.md](README.md)，实际阶段/功能完成及验收状态记入[实施进度](docs/IMPLEMENTATION_PROGRESS.md)。
- 保持 Material 3、Compose 和 Edge-to-Edge。优先复用 KitsuneScan 主题语义颜色、公共组件及集中维护的间距、圆角、文字层级与动效。公共样式改动要检查受影响页面与状态的一致性，并保留专业编辑器的中性画布、手势和操作行为。
- UI PR 对照 [UI_DESIGN.md](docs/UI_DESIGN.md) 的 Sxx 原型、组件尺寸和 Uxx 验收规则。偏离基线须先确认，经确认的设计与代码在同一 PR 同步；不能按代码反向追认设计。提供受影响页面截图或说明无法截图的原因。静态检查、模拟器交互和真机视觉验收分别报告，涉及主题、字体、窄屏或手势时按受影响场景验证。

## 测试、数据与交付

- 遵循[测试计划](docs/TEST_PLAN.md)，覆盖新行为、异常和回归。[实施进度](docs/IMPLEMENTATION_PROGRESS.md)仅在阶段、功能完成或验收状态变化时更新，普通小修、样式微调或测试补充不机械追加流水账；分别记录设计完成、Android 实现、CI 验证及真机验收，不得以模拟结果代替真实 AI、实机 NPU 或打印精度验收。
- Room 变更按测试计划保存已发布 Schema、提供显式迁移并验证真实覆盖安装的数据一致性。不得破坏基准文件或已提交文档版本，不得通过清空数据库、破坏性迁移或卸载重装解决兼容问题。
- Android 开发、功能变更和修正原则上在合并前交付当前开发分支的固定签名 Release 和 Debug APK，供代码 Review 及按三档规则执行必要的真机确认与合并。同仓 Android PR 自动完成固定签名 Standard 与私有 QNN 交付（含 Room Schema 变更时的自动跨版本覆盖验证），最终由 `Required verification` 统一汇总门禁，无需手动修改 CI 分支白名单，沿用现有 Secret；`workflow_dispatch` 保留为备用方式（细则见[固定签名 APK 交付](docs/PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)）。纯文档改动由 `Required verification` 自动跳过 Android 构建，仅执行必要文档与脚本检查。
- Android 任务的最终回复提供当前分支、完整提交 SHA、实际 `versionName`/`versionCode`、CI 结果及实际 Actions 运行详情，分别记录自动验证和真机验收状态，并必须附上本次验证通过的 APK 下载链接（Release 优先、Debug 随附）：公开产物附未过期 Artifact 直接下载链接（`https://github.com/sirarikako/KitsuneScan/actions/runs/<run_id>/artifacts/<artifact_id>`）；通过私有 Release 交付的受限个人构建（如未来个人 QNN 变体，目标仓 `sirarikako/KitsuneScan.PrivateReleases`）附对应 Release 页面及 `.apk` 直接下载链接（`https://github.com/sirarikako/KitsuneScan.PrivateReleases/releases/tag/<tag>` 与 `.../releases/download/<tag>/<filename>`）。交付条件及无法交付时的记录方式见[固定签名 APK 交付](docs/PHASE_01_ACCEPTANCE.md#固定签名-apk-交付)。

## 跨仓协作与隐私

- Lab 和主 App 不重复维护算法；Native 引擎升级按[架构](docs/ARCHITECTURE.md)、[图像流水线](docs/IMAGE_PIPELINE.md)及[模型管理](docs/MODEL_MANAGEMENT.md)记录版本、制品来源和实机验收，遵循双仓协作契约。
- 算法实验型原则上先在 Lab 专项真机验收并冻结。接口、辅助输出和联合验收走功能协作型：同仓 Lab PR 的 `Android Lab P0` 自动按精确 head SHA 检出并验证候选与合并兼容性（`workflow_dispatch` 保留为备用），主 App 开发分支即可固定引用该 SHA 并交付固定签名 Standard 与私有 QNN；已验证候选不因 Lab PR 后续追加提交而无故失效。主 App 真机证据可用于引擎验收，项目按实际影响选择；真机验收通过后直接在同一 Lab 功能 PR 追加精简验收档案与版本更新，经 `Required verification` 并以 **Merge commit** 合入 Lab `main`（保留实测 SHA 祖先链），在 Lab 侧执行 `scripts/verify_engine_freeze.py` 校验通过后打不可变注释 `engine-v*` tag，再更新主仓 gitlink 完成收尾。
- 合并主 App PR 前必须同时通过 `Required verification` 与独立的 `Formal engine for main`（校验冻结 tag、验收档案、引擎代码等价性及实测 SHA 祖先链）；候选集成 CI 和固定签名交付只证明开发验证，候选阶段 `Formal engine for main` 为红属正常门禁行为。对外发布仍须明确人工授权。
- 不提交 API 凭据、签名私钥、个人扫描素材、第三方模型或 SDK 二进制（不在源码仓库分发）。测试资料、外部 AI 与日志遵循原有隐私要求，品质和打印精度按[测试计划](docs/TEST_PLAN.md)及[打印设计](docs/PRINT_DESIGN.md)验收。
