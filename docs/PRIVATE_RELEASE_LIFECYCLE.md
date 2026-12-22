# 私有 APK 交付生命周期

主 App 使用 `app-qnn`，Android Lab 使用 `lab-qnn`。两者仅向所有者私有仓库 `sirarikako/KitsuneScan.PrivateReleases` 交付固定签名 APK。按产品前缀、渠道、versionCode 和完整性选择下载项。GitHub 的 Latest 标签属于整个仓库。

## 发布

- 在私有仓库 Releases 页面选择 `<产品前缀>-main-vc<versionCode>` 或 `<产品前缀>-pr-<PR号>-vc<versionCode>`。Release APK 用于日常安装，Debug APK 随同交付。标题显示产品、渠道、versionCode、短 SHA 和构建时间（标题后缀为 `UTC+8`）。说明和校验文件提供 APK 的 SHA-256。
- 主 App `qnnRelease` 同步在私有仓库发布独立的 R8 Mapping 归档 Release：`app-qnn-mapping-main-vc<versionCode>` / `app-qnn-mapping-pr-<PR号>-vc<versionCode>`（内含 `kitsunescan-qnn-release-mapping.txt`、`kitsunescan-qnn-release-mapping-metadata.json` 及 `kitsunescan-qnn-release-mapping-sha256.txt`），记录 Git SHA、`versionName`、`versionCode`、变体与实际交付固定签名 Release APK 的 SHA-256 及 DEX SHA-256，并在对应 APK Release 说明中提供直链。QNN Mapping 绝不上传至公开 Actions Artifact。
- CI 从已验证 APK 读取版本。在独立 Draft 上传资产并校验文件名称、状态、大小及 SHA-256，确认发布资格后公开给私有仓库的授权用户。PR Release 标记为 prerelease。发布后重新验证交付。
- 同一 Tag 的相同来源、构建提交、签名方式、版本及产物字节可重试。已发布交付经过验证后直接返回。部分上传的同内容 Draft 可续传。不同内容产生版本冲突并保留既有交付。已有较新交付时旧任务被拒绝。
- 同仓 PR 按最新 head 校验。Fork PR 仅验证。手动 dispatch main 交付 main，其他分支需唯一对应一个同仓开放 PR。Lab 的 `verification_only` 仍跳过交付。

## 保留与清理

| 渠道 | 保留规则 |
| --- | --- |
| main（APK） | 保留最新两个完整版本。更旧版本仅在这两个版本都包含它的构建提交时清理。 |
| 开放 PR（APK） | 每个 PR 保留最新一个完整版本。 |
| 已合并 PR（APK） | 保留到至少一个保留中的已验证 main APK 包含 GitHub 记录的合并结果。比较 merge、squash 或 rebase 后的合并提交与 main 构建提交的祖先关系。 |
| 已关闭且未合并（APK） | 从 GitHub 记录的关闭时间起保留至少 24 小时。 |
| main（QNN R8 Mapping：`app-qnn-mapping-main-vc*`） | 与 APK 轮换解耦：按 `built_at` 独立保留 **90 天**；若对应 APK Release 仍在保留期或属于最新 2 份已验证 `main` Mapping，则永不清理。 |
| PR（QNN R8 Mapping：`app-qnn-mapping-pr-*-vc*`） | 与 PR APK 清理/合并解耦：按 `built_at` 独立保留 **30 天**；若对应 PR APK Release 仍在保留期，则永不清理。 |
| 旧 dev | 归属、版本和来源可识别且存在完整的版本化 main 交付时清理。 |
| Draft | 明确归属本机制、暂存满 24 小时且起源 CI 已结束时清理。 |
| 归属或状态不明 | 保留，输出判断原因。 |

PR 关闭、构建 Workflow 完成、手动执行和每日 UTC 巡检均可触发检查。清理只从可信 main 检出脚本。发布和删除共享按产品及渠道划分的 Actions concurrency group。不同 PR 和产品可并行。私有 APK 与 QNN Mapping 均不经过源仓 Actions Artifact，因此发布锁覆盖同一渠道的自包含 QNN 作业及对应清理作业。清理在删除前重新读取完整 GitHub 状态。查询失败时保留资源，可等待事件或定时巡检补偿。

## 迁移与巡检

- 保留旧固定 main Tag 和下载链接。以版本化 Release 累积新回退版本。待两个版本化 main 交付完整且固定链接依赖已确认移除后，再评估旧 main 的清理。
- 旧 PR 发布遵循相同保留规则。无法从旧说明识别归属、版本或来源的项目保留。历史构建时间保持原记录。已发布的 `UTC` 和 `北京时间 (UTC+8)` 标题继续通过校验，Release Notes 和机器可读时间继续使用 UTC。GitHub 的 `created_at` 可能沿用目标提交日期，使用标题的北京时间构建时间和 `published_at` 判断新交付时间。Draft 的保留时钟使用独立记录的暂存时间。
- 手动运行 `Private APK lifecycle cleanup` 时默认启用 `dry_run`，同时输出 `app-qnn`（APK）与 `app-qnn-mapping`（R8 Mapping）的所识别 Release、保留项、清理候选和延迟原因。也可在源码目录配置 `GITHUB_REPOSITORY`、`SOURCE_TOKEN`、`PRIVATE_RELEASE_REPO` 和 `PRIVATE_RELEASE_TOKEN`，分别运行 `python3 scripts/release_lifecycle.py dry-run --prefix app-qnn` 与 `--prefix app-qnn-mapping`。Dry-run 只调用 GET。
- 未知或孤立 Tag 需要先核对归属。旧工作流仍使用固定 Tag 的分支建议同步 main 后重跑，避免新旧规则在同一渠道交替执行。Mapping 下载、校验与 Retrace 反混淆用法见 [阶段 01 验收](PHASE_01_ACCEPTANCE.md#r8-mapping-归档追溯与-retrace-使用)。
