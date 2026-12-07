# 私有 APK 交付生命周期

- `app-qnn-main` 固定主分支 Release，原签名、版本号、许可边界、产物名及主分支门禁不变。
- `app-qnn-pr-<PR号>` 每个同仓开放 PR 独立预发布，仅覆盖本 PR 的成功交付；同一渠道沿用 versionCode 严格递增检查。
- Fork PR 不交付私有 APK。手动 dispatch main 更新 main；非 main 分支必须唯一匹配同仓开放 PR，无法关联则仅验证，多 PR 歧义时明确报错。
- 交付和删除共用按渠道区分的 concurrency group；上传前检查 PR 仍开放且 head SHA 与本次来源一致。旧提交或已关闭 PR 跳过交付。
- PR 关闭或合并触发独立清理工作流，按可信 main 代码重新确认 PR 状态后删除 Release 和对应 Tag；重复执行安全。源 Android CI 完成时自动补偿清理已关闭 PR 和旧 dev 渠道（包括残留 Tag），不增加定时任务；也可手动运行清理工作流。main 与其他仓库前缀不参与清理。Fork 事件不触发私有清理；同仓 CI 完成触发的补偿扫描按仓库前缀串行化，PR 关闭事件独立排队。不存在的 PR 编号仅告警并保留，空 Tag 跳过。
- 迁移后旧 PR 应先同步最新 main，再重新运行 CI，避免旧工作流继续使用共享 dev 渠道。首次事件驱动清理会删除本仓旧 dev Release/Tag；不影响 main。
- APK 下载仍使用私有仓库 Release 页面和直接下载链接，将 tag 替换为对应 PR 渠道即可。不同 PR APK 仍共用原包名、固定签名和全局版本号策略，切换至较低 versionCode 仍受 Android 覆盖安装规则限制。
