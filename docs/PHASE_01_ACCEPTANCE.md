# 阶段 01 验收（V0.2）

基线：main e71d409（PR #1–#5 已合并）。本 PR 为验收准备，不等于实机验收完成。测试只使用合成图或用户自备资料，禁止提交真实私人扫描素材及个人文档。

本项目仅供本人使用；下文的固定签名 Release/Debug APK 为个人安装验收产物而非公开发行。`standard` 变体固定签名 APK 通过公开 Actions Artifact 交付并执行 API 36 覆盖安装验证；`qnn` 个人变体固定签名 APK 在独立单 Job 内完成固定签名与递增版本号校验后，仅推送至所有者私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 的 Release（`app-qnn-main` / `app-qnn-dev`），绝不上传公开 Artifact。

## 设计差异与完成条件

| 范围 | 当前状态 / 差异 | 处理 |
|---|---|---|
| 基础工程、Room、文件提交 | 已实现，schema v2、迁移及一致性检查 | CI 复验 |
| 扫描/图片/PDF | ML Kit BASE、系统相机、相册/SAF、保留 PDF；已落盘资产恢复 | 真机验证 Google 组件及取消/异常；完整外部 URI 队列恢复待补 |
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
| A02 | ML Kit 扫描 1 页/3 页、取消、无网络或组件未下载 | 成功保存；取消不新建文档；启动失败可降级 |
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

开发分支 → 提交 PR → CI 验证 → 固定签名 APK → 代码 Review 及必要的真机确认 → 用户确认合并。`main` 合并后仍自动构建固定签名 APK。日常安装验证优先使用固定签名 Release，调试使用同次运行的固定签名 Debug。

新建 Android 开发分支时，在当次任务的 [Android 工作流](../.github/workflows/android.yml)中把该可信同仓分支的精确名称一并加入 `push.branches` 和 `sign-and-verify` 授权条件。直接推送触发完整 CI，签名作业仅在同次普通门禁通过后运行。若当前提交没有适用的推送运行且需要交付，选择开发分支手动运行 Android 工作流。已有排队、运行中或成功的适用运行时，复用该运行。普通 PR 独立验证与 `main` 的合并候选，保留完整测试覆盖。同一开发分支或 PR 的新运行取消被替代的在途运行。纯文档变更无需额外构建 APK。

固定签名作业限 KitsuneScan 同仓明确授权的分支和 `push`／`workflow_dispatch` 事件。Standard 在普通 `pull_request`、Fork 或未授权分支上无法进入签名作业。同仓 QNN 沿用私有交付权限。通过 Lab 候选门禁及对应集成验证后，开发分支可取得固定签名候选包供真机验收。仓库写权限仅授予可信维护者，因为仓库级 Secret 的隔离依赖可信的工作流定义。签名沿用现有仓库 Secret `KITSUNESCAN_TEST_KEYSTORE_BASE64` 及固定私钥和证书，分支授权无需重新配置 Secret。Debug 和 Release 共用 `com.kitsunescan` 与工程配置中的版本号。Release 不可调试。

公开证书 SHA-256 固定在工作流的 `expected_fingerprint` 中，可用 `keytool -list -v` 或 `apksigner verify --print-certs <APK>` 核对。若以后需要转换 keystore 格式、别名或密码，使用 `keytool -importkeystore` 将同一私钥与证书导入新容器，并核对转换前后的指纹一致。指纹不匹配时签名作业失败。私钥与凭据不进入 Git、日志或构建产物。若已安装 APK 使用不同证书，应保留现场和数据，暂停覆盖安装。

**覆盖安装验证。** 工作流对最终 APK 核验固定证书、包名、同一版本和调试属性。用 API 36 模拟器安装固定签名 Debug，写入含原始扫描图、已提交处理结果和未提交编辑草稿的合成文档。依次用 `adb install -r` 覆盖至 Release、再覆盖至 Debug，验证实际 Room 记录、草稿指针、原件及结果文件与渲染输出。每次覆盖之间不卸载、不清数据、不重建样本。该用例验证同次构建的变体互装。涉及 Schema、目标 SDK 或跨分支兼容时，再用前一已验证的固定签名 APK 写入数据，覆盖安装候选版本并记录双方 SHA、版本号、Schema、设备与结果；可在 Android 工作流手动运行时提供 `upgrade_baseline_run`（上一个通过的 main 推送运行 ID），在独立模拟器上用旧签名 Debug 和匹配的旧仪器测试写入数据，再覆盖到本次 Release／Debug 并检查数据一致性。PR #27 的 v4 基线为运行 `47669372099`。签名产物必须与跨版本报告来自同一次运行。A12 真机另行记录，不将向前升级结果视为可回退。签名、版本或数据库不兼容时保留数据并暂停安装，当前没有完整备份功能。

**下载与记录。** 通过签名和模拟器覆盖安装后才上传 `kitsunescan-release-fixed-signature` 与 `kitsunescan-debug-fixed-signature`。最终回复附当前分支、完整提交 SHA、实际 `versionName`/`versionCode`、实际 Actions 运行详情和 CI 状态，并必须提供本次有效 APK 下载链接（Release 优先、Debug 随附）：公开产物使用实际运行与未过期的 Artifact ID 提供 `https://github.com/sirarikako/KitsuneScan/actions/runs/<run_id>/artifacts/<artifact_id>`；涉及受限运行时或权重的个人构建仅推送至私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 的 Release，回复直接附对应 Release 页面（`https://github.com/sirarikako/KitsuneScan.PrivateReleases/releases/tag/<tag>`）及 `.apk` 直接下载链接（`.../releases/download/<tag>/<filename>`），不上传公开 Artifact（GitHub 登录及仓库权限按需）。真机验收单独记录。缺少固定签名配置、测试结果或有效产物时，报告本次无法交付及实际运行详情。CI 临时包、未签名包和旧 APK 均不得替代本次产物。
