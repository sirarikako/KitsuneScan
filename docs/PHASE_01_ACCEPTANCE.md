# 阶段 01 验收（V0.2）

基线：main e71d409（PR #1–#5 已合并）。本 PR 为验收准备，不等于实机验收完成。测试只使用合成图或用户自备资料，禁止提交真实试卷及个人文档。

## 设计差异与完成条件

| 范围 | 当前状态 / 差异 | 处理 |
|---|---|---|
| 基础工程、Room、文件提交 | 已实现，schema v2、迁移及一致性检查 | CI 复验 |
| 扫描/图片/PDF | ML Kit BASE、系统相机、相册/SAF、保留 PDF；已落盘资产恢复 | 真机验证 Google 组件及取消/异常；完整外部 URI 队列恢复待补 |
| 文档管理 | 搜索/排序/网格列表/重命名/长按多选删除/上下移动 | 拖拽排序、独立设置页、主题自定义、动态色待补；底层未引用资源暂不 GC |
| 四层编辑 | 几何变换、视觉调整、统一渲染、草稿保存、恢复入口、会话内撤销重做 | 真机检查触摸、比例预设、缩放及预览；完整跨进程撤销栈、页间切换、渲染缓存/分块未实现 |
| AI Mock | Debug-only、进度/失败/取消/结果比较、确认应用、冲突保护 | CI + 真机；单页进程内，无正式持久队列；同步缩放和历史界面待后续 |
| 正式输出 | RenderSpec 原尺寸契约，默认16MP预算，超限明确失败 | 阶段02前验证 PDF 渲染尺寸、输出一致性、大图内存、PDF引擎选型 |
| 真实AI | 未接入 | 阶段03、模型授权及 Lab 品质评估；优先保留印刷试题内容 |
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

[Fixed-signature APKs 工作流](../.github/workflows/fixed-debug-apk.yml)从受授权的同仓分支手动运行。无需签名凭据的构建与完整 API 36 测试通过后，受保护的签名作业才使用 KitsuneScan 现有开发密钥。Debug 和 Release 使用同一既有证书、`com.kitsunescan` 和工程配置里的版本号。Release 不可调试。普通 CI 的 `*-ci` 产物仅供验证。

**维护者配置。** 在 Settings → Environments 创建 `kitsunescan-fixed-signing`，选用 Selected branches and tags，仅列出经授权的确切分支名（如 `main` 和已审阅的同仓开发分支），不添加 tag 或通配规则。配置 Required reviewers（必需审核人），并取消勾选 Allow administrators to bypass configured protection rules（允许管理员绕过保护规则）。个人维护者可作为指定审核人，审批自己手动触发的构建，因此无需启用 Prevent self-review。每次部署仍须通过审核，审核时核对该次运行分支、完整 SHA、工作流变更和普通测试结果。若仓库方案不支持所需保护，暂不配置签名 Secret。

- 在该 Environment 内配置 `KITSUNESCAN_FIXED_KEYSTORE_B64`、`KITSUNESCAN_FIXED_STORE_PASSWORD`、`KITSUNESCAN_FIXED_KEY_PASSWORD`、`KITSUNESCAN_FIXED_KEY_ALIAS`。使用 KitsuneScan 原开发 keystore 及原 alias；迁移前后确认指纹一致。使用仓库管理员权限确认旧 `KITSUNESCAN_DEBUG_*` 仓库级 Secret 已删除，避免旧工作流或分支继续取得密钥。新签名 Secret 只设置在受保护的 Environment，仓库级和组织级均不设置同名值。
- 在同一 Environment 设置变量 `KITSUNESCAN_FIXED_CERT_SHA256`，以已验证的 KitsuneScan 安装包或原 keystore 的证书为准。可使用 Android SDK Build Tools 的 `apksigner verify --print-certs <APK>` 核对现有安装包。凭据和私钥不进入聊天、Git、日志或产物。未能确认原密钥或指纹时停止交付；已安装其他证书的设备须先保护现场和数据。

**覆盖安装验证。** 工作流对最终 APK 核验固定证书、包名、同一版本和调试属性。用 API 36 模拟器安装固定签名 Debug，写入含原始扫描图、已提交处理结果和未提交编辑草稿的合成文档。依次用 `adb install -r` 覆盖至 Release、再覆盖至 Debug，验证实际 Room 记录、草稿指针、原件及结果文件与渲染输出。每次覆盖之间不卸载、不清数据、不重建样本。该用例验证同次构建的变体互装。涉及 Schema、目标 SDK 或跨分支兼容时，再用前一已验证的固定签名 APK 写入数据，覆盖安装候选版本并记录双方 SHA、版本号、Schema、设备与结果；A12 真机另行记录，不将向前升级结果视为可回退。签名、版本或数据库不兼容时保留数据并暂停安装，当前没有完整备份功能。

**下载与记录。** 通过签名和模拟器覆盖安装后才上传 `kitsunescan-release-fixed-signature`（优先日用）与 `kitsunescan-debug-fixed-signature`（调试）。按实际运行与 Artifact ID 提供 `https://github.com/sirarikako/KitsuneScan/actions/runs/<run_id>/artifacts/<artifact_id>`（GitHub 登录及仓库权限按需），附分支、完整提交 SHA、证书与验证状态。缺少固定签名配置、审核、测试结果或有效产物时报告本次无法交付及实际运行详情；不以 CI 临时包、未签名包或旧 APK 代替。
