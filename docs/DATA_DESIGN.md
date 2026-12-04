# 数据设计 V0.2

Room 管理元数据，图片/PDF/模型保存在独立文件。实体：Document、DocumentPage、SourceAsset、GeometryRevision、RestorationRevision、MaskRevision、AdjustmentRevision、PageEditRevision、EditDraft、PhysicalSize、ProcessingJob、ProcessingJobItem、ModelPackage、PrintPreset、PrinterCalibration、Folder、ApiUsage。PageEditRevision 为各层引用组成的不可变快照；撤销/重做切换快照。所有复原及遮罩引用合法的几何版本。PDF 可由多页共享，不能随一页删除。

源文件、几何缓存、复原、遮罩、模型、缩略图、staging、exports、backups 分目录；持久化元数据用相对路径或稳定 ID。缓存可再生，原始文件永不自动清除。扫描返回后立即复制到持久化存储并建立文档草稿；编辑草稿防抖保存、操作结束提交。完成=应用版本，取消=放弃未提交编辑，返回时明确保存/放弃，异常退出可恢复。

文件提交协议：持久化任务/目标 ID -> 同一文件系统 staging 写入并校验 -> 原子重命名（必要时同步文件及目录） -> Room 事务发布版本和任务状态 -> 安全回收。启动检查未提交任务、缺失/损坏文件、孤儿文件；根据日志恢复或回收；不得回收仍被历史、草稿、任务或共享 PDF 引用的文件。空间不足/损坏明确提示，保留已完成页。异常终止后逐页恢复，不重新推理已提交页面。

P1 备份：版本化 ZIP + 校验清单，数据库一致性快照和持久化资产/版本/预设；模型默认不含，仅保留标识/配置；API 凭据不备份；先验证再恢复，不覆盖有效数据。缓存不备份。存储管理区分原件、复原、模型、历史、缓存及容量提醒。
