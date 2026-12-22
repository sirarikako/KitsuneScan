# 阶段 01 验收（V0.2）

基线：main e71d409（PR #1–#5 已合并）。本 PR 为验收准备，不等于实机验收完成。测试只使用合成图或用户自备资料，禁止提交真实私人扫描素材及个人文档。

本项目仅供本人使用；下文的固定签名 Release/Debug APK 为个人安装验收产物而非公开发行。`standard` 变体固定签名 APK 通过公开 Actions Artifact 交付并执行 API 36 覆盖安装验证；`qnn` 个人变体固定签名 APK 在独立单 Job 内完成固定签名与递增版本号校验后，仅推送至所有者私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 的 Release（`app-qnn-main-vc<versionCode>` / `app-qnn-pr-<PR号>-vc<versionCode>`），绝不上传公开 Artifact。

## 设计差异与完成条件

| 范围 | 当前状态 / 差异 | 处理 |
|---|---|---|
| 基础工程、Room、文件提交 | 已实现，schema v2、迁移及一致性检查 | CI 复验 |
| 扫描/图片/PDF | ML Kit 三种可配置扫描模式（默认 FULL）、系统相机、相册/SAF、保留 PDF；已落盘资产恢复 | 真机验证 Google 组件及取消/异常；完整外部 URI 队列恢复待补 |
| 文档管理 | 搜索/排序/网格列表/重命名/长按多选删除/上下移动 | 拖拽排序、独立设置页、主题自定义、动态色待补；底层未引用资源暂不 GC |
| 四层编辑 | 几何变换、视觉调整、统一渲染、草稿保存、恢复入口、会话内撤销重做 | 真机检查触摸、比例预设、缩放及预览；完整跨进程撤销栈、页间切换、渲染缓存/分块未实现 |
| AI Mock | Debug-only、进度/失败/取消/结果比较、确认应用、冲突保护 | CI + 真机；单页进程内，无正式持久队列；同步缩放和历史界面待后续 |
| 正式输出 | RenderSpec 原尺寸契约，默认16MP预算，超限明确失败 | 阶段02前验证 PDF 渲染尺寸、输出一致性、大图内存、PDF引擎选型 |
| 真实AI | 未接入 | 阶段03、模型授权及 Lab 品质评估；优先保留原文档的印刷文字、图形与版面结构 |
| 精准打印 | 尚未开始 | 阶段02，需物理尺寸确认与实机校准 |

## 自动验收

- Debug/Release build、JVM、lint、Room schema 检查、API36 instrumentation。
- 既有导入、恢复、数据库迁移、四层渲染、Mock 协调器回归。
- 新增真实 Compose UI 流程：打开合成文档、旋转、撤销重做、保存、重新打开并放弃；Mock 放弃/应用；Activity recreation 后保存草稿返回详情。外部选择器不属于该 UI 测试覆盖。
- 新增源文件读取失败即时记录、复原尺寸不一致拒绝。
- CI 通过不代表实机扫描、进程杀死、长时间运行、模型推理或打印测试通过。

## S25 真机验收（待执行）

| ID | 操作 | 预期 |
|---|---|---|
| A01 | 首次启动、深浅色、重启 | 无崩溃，文档保留 |
| A02 | ML Kit 三种模式分别从首页及详情扫描 1 页/3 页（含扫描器内相册）、改设置后重启扫描器、取消、无网络或组件未下载 | 成功保存；取消不新建文档；启动失败可降级 |
| A03 | 系统相机、相册多图、SAF 图片 | 原始文件保留；方向正确；顺序正确 |
| A04 | 导入多页 PDF（300 DPI），追加到文档 | 页数正确；原 PDF 保留；物理尺寸正确 |
| A05 | 删除共享 PDF 的某一页、重命名、重排、多选删除 | 其他页可正常读取 |
| A06 | 裁剪、四点透视、比例锁定、旋转、翻转、拉正 | 坐标正确；原件不覆盖；缩放和拖动正常 |
| A07 | 调整亮度/对比度/锐化、灰度/黑白、撤销重做 | 预览正确；释放滑杆保存；不会产生大量历史 |
| A08 | 保存后返回，重新进入；另一次编辑后放弃 | 缩略图更新；放弃不更改正式结果 |
| A09 | 改动后从系统设置强制停止 App，再启动 | 首页出现恢复入口；恢复或放弃可用；正式版本不被草稿覆盖 |
| A10 | Debug Mock 正常/失败/取消，分割/单图/并排；确认、撤销 | 测试水印明确，未确认结果不覆盖 |
| A11 | 12MP图片连续浏览编辑10页，记录耗时及PSS | 无OOM、崩溃或明显持续增长；实测记录，不预设已通过 |
| A12 | 用已有固定签名安装包写入测试资料，再覆盖安装当前固定签名 APK | 证书指纹一致，旧数据库、原件、既有文档、草稿及处理结果均保留并可读 |

实际扫描、导入、恢复、编辑及模拟处理基本链路通过后才可判定阶段 01 验收完成；阻塞问题先修复。其他体验与后续功能差异保留在进度记录，不宣称全部 V0.2 完成。

## 固定签名 APK 交付

开发分支 → 提交 PR → CI 验证 → 固定签名 APK → 代码 Review 及按三档规则执行必要的真机确认与合并。`main` 合并后仍自动构建固定签名 APK（纯文档合并通过 `push.paths-ignore` 跳过）。日常安装验证优先使用固定签名 Release，调试使用同次运行的固定签名 Debug。

新建 Android 开发分支并提交同仓 PR 后，[Android 工作流](../.github/workflows/android.yml)先由 `Detect changed scope` 基于完整 PR 差异（`HEAD^1..HEAD`）判断范围：仅涉及文档或根目录素材的 PR（`**/*.md`、`docs/ui-prototypes/**`、`assets/**`，不含应用内 `app/src/main/assets/**`）自动跳过 Android 构建并仅执行脚本单测与 `Required verification`；代码或引擎引用变更（含无法判断时 fail-closed）自动执行 `Engine integration provenance`、`verify`（Standard 编译、单测、Lint、16 KiB 与 Room Schema 校验并产出 APK）、并行的 4 分片 `instrument-standard (0/1/2/3)`（基于 API 36 AVD 快照缓存执行全部仪器测试，命中 `scripts/ci_scope.py` 截图范围或手动开启 `capture_comparison_screenshots` 时，分片 0、3、2 分别采集浅色、深色、大字体布局截图（`comparison-screenshots-light`、`comparison-screenshots-dark`、`comparison-screenshots-large-text`），分片 1 采集 W7/W8 裁剪与画笔动效截图 `comparison-screenshots-motion`）、`sign-and-verify`（与分片仪器测试并行完成固定签名与模拟器覆盖安装验证，仅在四个 `instrument-standard` 分片均完整成功后才上传固定签名 Standard APK）及 QNN 构建和私有交付，最终由 `Required verification` 统一汇总为 GitHub 必需门禁（`Formal engine for main` 保持独立门禁）。原有 `verify` / `sign-and-verify` 作业名与产物名保持不变，`scripts/upgrade_baseline.py` 在兼容历史 `main` 基线的同时对新分片基线校验全部分片成功。QNN 默认通过 `qnn-verify-and-private-release` 等待全部 Standard 校验及覆盖安装结束后构建。QNN APK 只在同一 Job 内编译、校验、签名及私有交付。不再需要在 `android.yml` 手动维护开发分支白名单，也避免同一提交重复触发 `push` 与 `pull_request` 两轮完整 CI。仅文档或根目录素材的 `main` 推送跳过 Android 工作流，其余合并推送继续自动交付；`workflow_dispatch` 保留为同仓分支手动触发、手动指定基线或按需抓取对比截图的备用方式。同一开发分支或 PR 的新运行取消被替代的在途运行。Review 与必要验收完成前不得开启 GitHub `Auto-merge`；开启后如追加提交须先取消并补做差分 Review。

仅同仓 PR #53 的 `pull_request` 运行使用 `qnn-parallel` 替代串行 QNN 作业。它在 `verify` 成功后与模拟器并行构建，在同一 Runner 上持有 `pr-53` 频道锁，最多等待 30 分钟。四个分片和 `sign-and-verify` 全部成功后才能使用签名密钥和私有发布凭据。等待失败或超时阻止交付。该频道的清理可能推迟。最终门禁仍要求本次选定的 QNN 作业成功，其他 PR、主分支和手动运行沿用原流程。

固定签名作业限 KitsuneScan 同仓可信触发（`main` 推送、同仓 `pull_request` 或 `workflow_dispatch`）。Fork PR 与跨仓触发严格隔离：不上传签名输入、跳过 `sign-and-verify`、不暴露密钥、不推送私有 Release（仅执行普通 `verify` 与 QNN 构建/单测/Lint/16 KiB 检查）。通过 Lab 候选门禁及对应集成验证后，开发分支即可取得固定签名候选包供真机验收。仓库写权限仅授予可信维护者，因为仓库级 Secret 的隔离依赖可信的工作流定义。签名沿用现有仓库 Secret `KITSUNESCAN_TEST_KEYSTORE_BASE64` 及固定私钥和证书，开发分支无需重新配置 Secret。Debug 和 Release 共用 `com.kitsunescan` 与工程配置中的版本号。Release 不可调试。

公开证书 SHA-256 固定在工作流的 `expected_fingerprint` 中，可用 `keytool -list -v` 或 `apksigner verify --print-certs <APK>` 核对。若以后需要转换 keystore 格式、别名或密码，使用 `keytool -importkeystore` 将同一私钥与证书导入新容器，并核对转换前后的指纹一致。指纹不匹配时签名作业失败。私钥与凭据不进入 Git、日志或构建产物。若已安装 APK 使用不同证书，应保留现场和数据，暂停覆盖安装。

**覆盖安装验证。** 工作流对最终 APK 核验固定证书、包名、同一版本和调试属性。用 API 36 模拟器安装固定签名 Debug，写入含原始扫描图、已提交处理结果和未提交编辑草稿的合成文档。依次用 `adb install -r` 覆盖至 Release、再覆盖至 Debug，验证实际 Room 记录、草稿指针、原件及结果文件与渲染输出。每次覆盖之间不卸载、不清数据、不重建样本。该用例验证同次构建的变体互装。工作流通过 `scripts/upgrade_baseline.py` 自动识别 `app/schemas/` 变更：无 Schema 变更时不重复执行跨版本覆盖测试；存在 Room Schema 变更时，自动查找最新且产物未过期的合规 `main` 固定签名构建（校验仓库来源、分支、事件、作业状态及基线 APK、测试包与 `room-schema` 的精确提交一致性），在同一模拟器内先执行「旧 `main` 签名 Debug 写数 → 本次 Release 覆盖 → 本次 Debug 覆盖」，再清理重置后执行同版本覆盖检查；找不到合规基线时明确失败，不静默跳过。涉及目标 SDK 等非 Schema 场景时，仍可通过 `workflow_dispatch` 的 `upgrade_baseline_run` 手动指定 `main` 运行 ID 作为备用方式。存在数据库迁移时，须在跨版本覆盖验证通过后才交付本次固定签名 Standard 与私有 QNN APK，且签名产物与跨版本报告来自同一次运行。具体 PR 的历史基线记录见[实施进度](IMPLEMENTATION_PROGRESS.md)。A12 真机另行记录，不将向前升级结果视为可回退。签名、版本或数据库不兼容时保留数据并暂停安装，当前没有完整备份功能。

**下载与记录。** 通过签名和模拟器覆盖安装后才上传 `kitsunescan-release-fixed-signature`、`kitsunescan-debug-fixed-signature` 与独立的 `kitsunescan-release-mapping`，并继续交付私有 QNN Release 及其私有 Mapping 归档。最终回复附当前分支、完整提交 SHA、实际 `versionName`/`versionCode`、实际 Actions 运行详情和 CI 状态，并必须提供本次有效 APK 下载链接（Release 优先、Debug 随附）：公开产物使用实际运行与未过期的 Artifact ID 提供 `https://github.com/sirarikako/KitsuneScan/actions/runs/<run_id>/artifacts/<artifact_id>`；涉及受限运行时或权重的个人构建仅推送至私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 的 Release，回复直接附对应 Release 页面（`https://github.com/sirarikako/KitsuneScan.PrivateReleases/releases/tag/<tag>`）及 `.apk` 直接下载链接（`.../releases/download/<tag>/<filename>`），不上传公开 Artifact（GitHub 登录及仓库权限按需）。真机验收单独记录。缺少固定签名配置、测试结果或有效产物时，报告本次无法交付及实际运行详情。CI 临时包、未签名包和旧 APK 均不得替代本次产物。

### R8 Mapping 归档、追溯与 Retrace 使用

Release 变体均启用 R8 混淆；`verify` 与 `qnn-verify-and-private-release` 通过 `scripts/archive_mapping.py` 强制校验 `mapping.txt` 存在、非空且为有效 R8 文本（缺失或为空立即阻断 CI），并通过 `scripts/verify_apk_packaging.py` 严格校验各变体 ABI、必需库、禁止库、QNN 允许列表、ZIP 完整性与 Release 双包 DEX 一致性。

| 变体 | 归档位置 | 归档文件 | 保留期限 | 历史追溯方式 |
|---|---|---|---|---|
| `standardRelease`（ARM64 交付包） | 主仓 GitHub Actions 独立 Artifact `kitsunescan-release-mapping`（与固定签名 APK 同次运行；`verify` 在二次构建 x86_64 模拟器伴随包前先快照保存首轮 ARM64 `mapping.txt`，避免被覆盖） | `kitsunescan-standard-release-mapping.txt`、`kitsunescan-standard-release-mapping-metadata.json`、`kitsunescan-standard-release-mapping-sha256.txt` | **90 天**（显式 `retention-days: 90`） | 按崩溃设备上的 `versionName`（含 `+b<run_number>.<sha7>`）或 `versionCode` 定位对应 Actions 运行记录，下载该次运行的 `kitsunescan-release-mapping`，核对 metadata 中的 `apk_sha256`、`dex_sha256`、`git_sha` 与 `version_code` |
| `qnnRelease`（ARM64 个人包） | 私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 独立版本化 Release `app-qnn-mapping-main-vc<versionCode>` / `app-qnn-mapping-pr-<PR号>-vc<versionCode>`（严禁上传公开 Artifact） | `kitsunescan-qnn-release-mapping.txt`、`kitsunescan-qnn-release-mapping-metadata.json`、`kitsunescan-qnn-release-mapping-sha256.txt` | **`main` 90 天、`pr-*` 30 天**（与 APK 轮换清理独立；对应 APK 仍在保留期内时永不删除，且 `main` 至少保底保留最新 2 份） | 即使旧 APK Release 已随新版本轮换或 PR 合并被清理，仍可直接按设备上的 `versionCode` 查找对应 `app-qnn-mapping-<channel>-vc<versionCode>` Release，并核对 `apk_sha256`、`git_sha` 与 `version_name` |

**下载与校验：**
1. 获取设备当前安装版本：`adb shell dumpsys package com.kitsunescan | grep -E 'versionCode|versionName'`（`versionName` 形如 `0.1.0-dev-qnn+b123.abcdef1` 或 `0.1.0-dev-standard+b123.abcdef1`）。
2. 下载对应归档并校验完整性：
   - Standard：`gh run download <run_id> -R sirarikako/KitsuneScan -n kitsunescan-release-mapping -D ./mapping-std && (cd ./mapping-std && sha256sum -c kitsunescan-standard-release-mapping-sha256.txt)`
   - QNN：`gh release download app-qnn-mapping-main-vc<versionCode> -R sirarikako/KitsuneScan.PrivateReleases -D ./mapping-qnn && (cd ./mapping-qnn && sha256sum -c kitsunescan-qnn-release-mapping-sha256.txt)`
3. 对照 `*-mapping-metadata.json` 中的 `version_code`、`version_name`、`git_sha` 与 `apk_sha256`（如有原 APK 文件，可用 `sha256sum <apk>` 精确复核）。

**Retrace 反混淆：**
- 使用 Android SDK Command-line Tools 自带的 `retrace`（通常位于 `$ANDROID_HOME/cmdline-tools/latest/bin/retrace`）：
  ```bash
  retrace kitsunescan-qnn-release-mapping.txt crash-stacktrace.txt
  # 或直接对实时/导出 logcat 反混淆：
  adb logcat -d | retrace kitsunescan-standard-release-mapping.txt
  ```
- 如本机仅有 Gradle 缓存中的 `r8.jar`（无需单独安装 cmdline-tools）：
  ```bash
  java -cp <path-to-r8.jar> com.android.tools.r8.retrace.Retrace kitsunescan-qnn-release-mapping.txt crash-stacktrace.txt
  ```
