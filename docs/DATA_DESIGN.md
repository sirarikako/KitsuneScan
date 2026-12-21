# 数据设计 V0.2

Room 管理元数据，图片/PDF/模型保存在独立文件。实体：Document、DocumentPage、SourceAsset、GeometryRevision、RestorationRevision、MaskRevision、AdjustmentRevision、PageEditRevision、EditDraft、PhysicalSize、ProcessingJob、ProcessingJobItem、ModelPackage、PrintPreset、PrinterCalibration、Folder、ApiUsage。PageEditRevision 为各层引用组成的不可变快照；撤销/重做切换快照。所有复原及遮罩引用合法的几何版本。PDF 可由多页共享，不能随一页删除。

源文件、几何缓存、复原、遮罩、模型、缩略图、staging、exports、backups 分目录；持久化元数据用相对路径或稳定 ID。缓存可再生，原始文件永不自动清除。扫描返回后立即复制到持久化存储并建立文档草稿；编辑草稿防抖保存、操作结束提交。完成=应用版本；S13「应用结果」直接正式提交。取消=放弃未提交编辑，返回时仅对未提交的修改询问保存/放弃，异常退出可恢复。

文件提交协议：持久化任务/目标 ID -> 同一文件系统 staging 写入并校验 -> 原子重命名（必要时同步文件及目录） -> Room 事务发布版本和任务状态 -> 安全回收。启动检查未提交任务、缺失/损坏文件、孤儿文件；根据日志恢复或回收；不得回收仍被历史、草稿、任务或共享 PDF 引用的文件。空间不足/损坏明确提示，保留已完成页。异常终止后逐页恢复，不重新推理已提交页面。

P1 备份：版本化 ZIP + 校验清单，数据库一致性快照和持久化资产/版本/预设；模型默认不含，仅保留标识/配置；API 凭据不备份；先验证再恢复，不覆盖有效数据。缓存不备份。存储管理区分原件、复原、模型、历史、缓存及容量提醒。

## 阶段 01-2 首批实现约束

单进程唯一 ScanData 持有数据库及 AssetStore，启动恢复后开放 Repository。资产路径由 UUID 生成，不接受外部路径；WRITING/PREPARED/READY/BROKEN 持久化，临时数据写完同步及记录 SHA256 后原子移动，PREPARED 恢复时核对哈希；READY 启动检查长度，读取时校验哈希。未知/损坏正式文件保留，不自动回收。现阶段资产和页面关联分开提交，因此未引用的 READY 资产保留，未来通过导入任务事务或恢复关联；暂不提供删除/GC。文件内容语义验证由后续导入器负责。文件同步不等于断电时目录和数据库的联合事务。

外部请求在 App 私有目录保留有序 UUID 日志。接收时预留目录，逐文件流式写入并同步，复制结束后用原子重命名发布请求。待处理上限为 8 个请求与合计 1 GiB，单个资源仍为 512 MiB。未发布的接收记录在启动时报告中断并清理。已发布请求不依赖 provider 持续授权。

新文档 ID 取请求 UUID，资源 ID 由该 UUID 与输入索引派生。成功写入继续经过 AssetStore 的哈希与原子发布。pending_imports 消费与页面关联处于同一 Room 事务。资源永久失败时按原序跳过。暂时无法发布资源或提交关联事务时，暂停当前请求及后续资源的提交。存活的分享日志由队列恢复，旧版已无日志的待关联资源由 Room 启动恢复。旧版记录已有后续页时，仅在现有来源页仍按输入顺序排列的前提下，在第一个后续页前插入待关联页，否则追加到末尾。现有页面保持相对顺序，已消费关联的资源或用户删除的文档不重建。

分享日志分别记录暂停、导入结果、业务完成及界面消费。Room 提交后原子写入结果（页面 ID 与是否完整成功），再写业务完成标记。若在结果落盘前中断，恢复用原稳定 ID 和待关联记录找回已提交页面；结果落盘后重试直接读取结果，即使业务完成标记尚未写入。界面恢复到可安全切换时重新核对存活页面，完整成功按剩余页数分流，部分失败只提示。界面在打开去手写的同一主线程回调中先确认消费，消费成功后的重试仅清理暂存字节及原子重命名 `.done`。旧日志只有业务完成标记时继续清理。若进程恰好在消费标记写入后、界面更新前被终止，本次弹窗可能未显示；已确认消费的结果不会重放。暂停请求仍计入容量限制；显式重试加入可运行队尾，并保留暂停标记直至收尾成功。文件日志与 Room 不共享跨介质断电事务。

PageHead 独立存储当前快照和 generation；草稿含唯一 token、base generation 和工作版本，自动保存/完成/取消均验证 token 与 generation，防止延迟写入及 ABA 冲突。草稿工作版本不可变，保留历史。当前持久化 API 已实现，UI 防抖/自动提交与 undo/redo 操作栈后续接入。Room schema 生成于 app/schemas，首次 CI 生成的 v1 schema 已复核并提交；禁止 destructive migration。

## V0.2.1 复原执行元数据及阶段 03 衔接

RestorationRevision 继续关联锁定的输入资产、几何版本、输出资产/尺寸及对齐状态；实际执行信息由引擎返回并在原子发布复原版本时保存。不能将请求侧 config.backend 或 serializedParameters 当作实际执行结果。

- 扩展阶段 01 的 RestorationResult（保留 job/geometry/output 关联及提交校验），携带实际执行元数据：engineId、engineVersion、pipelineVersion、pipelineVariant（标准实现为空；实验实现记录基础规范及变体，尚无冻结规范则 pipelineVersion 为空）、模型 ID/version/SHA256、profileId、profileVersion、各配置对象的 schemaVersion（分别记录，不与 configJson 自身 schemaVersion 混淆）、完整实际生效参数（含实际放大倍率、尺寸/坐标映射、前后处理及保护策略/版本、运行精度、tile/halo/blend 等）、actualBackend、实际 EP、整次后端回退及原因、部分算子混合执行信息和验证采样范围（首块/已验证 Session 缓存等，不推断全页）、耗时。区分请求与实际结果；无适用项或不可确认的信息明确为空/未知，不伪造。错误或取消任务记录真实状态，不冒充成功复原。
- 优先使用现有 RestorationRow 字段及 configJson 承载信息；configJson 采用 schemaVersion 的版本化结构，区分 requestedConfig 与 effectiveConfig/执行元数据，已有独立字段与 JSON 不得矛盾。兼容旧 Mock/旧格式，缺失的历史信息保持未知，不将 Mock 标记为真实 AI。不要求逐像素可复现，但保证追溯实际版本和策略。
- 已提交历史结果独立于当前模型包/库版本及配置；删除模型不删除复原资产，升级不自动重跑旧页。未完成任务恢复必须校验冻结的输入、模型及配置/引擎兼容性，不可无提示替换执行版本；已提交页面不重复推理。临时中间图不作为正式资产，按 staging 生命周期回收。
- 本次 V0.2.1 仅补充设计，不修改 Room Schema。阶段 03 按 V0.2 既有范围实现尚缺的 ModelPackage、ProcessingJob、ProcessingJobItem 等持久化实体及必要的契约扩展；根据实际需要进行非破坏性 Room 迁移、提交 schema 并测试旧数据及异常恢复，不将本次“不改库”解释为阶段 03 禁止迁移。

## 核心功能补完：局部修整的数据契约

- 启用二值化的单页及批量整页推理为基础 `RestorationRevision` 保存对齐的单通道无损二值化参照图（可按 1-bit 存储）、该次处理明确记录的白底值及来源流水线版本。参照图携带几何版本、像素尺寸和资产引用，经 staging 校验后与初次 AI 基图一同关联复原版本。历史和草稿共享在用资产，模型移除或算法升级后仍可输出已保存的修整。
- Room v6 通过 5→6 显式迁移新增可空外键 restorations.rgbReferenceAssetId 及索引。RGB_REFERENCE 为无损 PNG，和 KBR1 引用互斥，RGB 的 whiteBackground 为空。两种参照均为空且无二值白底记录时使用该结果绑定的不可变来源和几何。旧笔迹缺 fill 时用 RECORDED，RGB 新擦除写 OPAQUE_WHITE。启动回收、候选替换和失败清理仅删除无复原行引用的参照。
- `local_ai_settings_v1` 以 preprocessing_v1 单独保存预处理，旧二值布尔值迁移为黑白净化或不增强，新装默认 AUTO、清理边缘开启、去彩笔关闭。高斯窗口、偏移和随倍率规则继续使用 BALANCED 配置。其他 AI 预设保留。导入弹窗的临时选择不写入偏好。旧任务缺新字段时只读原配置，新增阶段均关闭。
- 页快照引用初次 AI 基图、既有矩形遮罩和不可变、带格式版本的 L3 笔刷序列。每笔保存工具、归一化中心路径和以页面短边为基准的归一化笔刷宽度。旧的纯矩形记录按原格式读取，笔刷序列为空。S31 退役不改变 Room v5、迁移或 MaskRow。S36 追加笔迹时保留旧 `regionsJson` 原文并更新 `strokesJson`。无历史矩形的笔刷遮罩写入 `[]`。新整页 AI 候选不继承旧结果的矩形、笔迹、调整或滤镜。单页应用只保留本次候选的 L3，批处理成功页的 L3 为空，两者的新版本 `adjustmentId` 均为空。调整、滤镜与物理尺寸派生保留遮罩内容，历史切换恢复完整快照。
- 仅修改打印物理尺寸时，像素几何不变，派生版本继承参照资产、显式白底值和笔刷序列，相关几何引用与新版本一致。当前包括 90° 旋转、翻转、裁剪、拉正和透视在内的实际像素几何变更，均解除当前 L2–L4 关联，保留旧快照；等效几何不新增版本。90° 旋转复用、坐标重映射不属于本次实现。
- S36 未应用的笔迹留在工作区，S13 确认前沿用候选生命周期，应用时在同一事务内把候选及修整写成一个不可变版本、更新正式页头并删除当前草稿。仅再次进入编辑时才创建新草稿。任一步失败均回滚，旧草稿和正式页头仍有效。工具内步骤及候选撤销不写入 edit_revisions。S05 已应用修整随页草稿持久化。写入前验证页、几何、初次 AI 基图、草稿及工作版本，版本引用与草稿推进在同一事务发布。取消、失败或中断按现有文件协议处理，保护正式版本、历史、任务和草稿在用的资产。

坐标、像素及混合规则见 [图像流水线](IMAGE_PIPELINE.md#核心功能补完局部修整)。

## 持久化页面缩略图

- 首页 S01 与文档详情 S04 共用 App 私有持久化目录 `filesDir/scan-data/thumbnails/v1/{pageId}/{revisionId}.webp`（不放在 `cacheDir`，应用配置 `android:allowBackup="false"` 且未加入 FileProvider 路径）。不新增 Room 表及数据库迁移。
- 规格：与正式缩略图一致，长边最大 512px、保持原宽高比、不放大小图；采用 `Bitmap.CompressFormat.WEBP_LOSSY` 品质 85。缩略图属于可再生派生文件，不作为正式图像处理或编辑器高清预览输入。
- 三级读取顺序：一级为现有主线程内存缓存 `ThumbnailCache`（命中时不触发磁盘 IO 或协程调度，保留既有 32 MiB 预算及 8 MiB 首页封面保护）；二级为 `ThumbnailCoordinator` 经轻量 SQL 查询（仅读几何、MOCK 标记及正式资产 `READY` 状态，不构建完整 `RenderSnapshot` 也不调用 `PageRenderer.render`）校验尺寸后直接解码持久化 WebP，保留 `PageThumbnailRaster` 及 `EditorEntryPreview` 交接语义；三级在缺失、空文件、损坏、尺寸不符或正式资产非 `READY` 时回退正式 `PageRenderer.render`，先向 UI 返回结果并异步写入磁盘。
- 版本与并发保护：以 `(pageId, revisionId)` 绑定不可变已提交版本，不保存未提交草稿；写入经同目录唯一 `.tmp` 文件并在原子重命名发布前加页级锁复核当前 `page_heads.revisionId`，防止旧任务覆盖新版本或为已删除页面创建孤儿文件。同 `(pageId, revisionId)` 的并发请求及主动/按需加载去重合并，生命周期不绑定单个列表项。
- 主动生成与生命周期清理：页面导入（`appendPage`）、草稿提交（`commitDraft` / `commitRestoration`）、批量去手写提交（`commitBatchRestoration`）及历史版本切换（`selectRevision`）在事务完成后异步入队单并发后台队列（让路给前台可见读取，同页快速连续提交按最新版本合并）；文档重命名、页面排序及草稿取消不触发重绘。新版本发布后异步清理同页旧版 `.webp`，页面/文档永久删除后异步删除对应目录；全量维护（清理旧格式版本目录、孤儿目录及残留 `.tmp`）默认每 7 天最多成功执行一次（格式版本升级或时钟异常回拨时强制执行），通过轻量本地配置记录上次成功时间与格式版本，未达周期不遍历目录也不查库，执行时采用单次批量查询 `page_heads` 并在破坏性清理前加页级锁复核最新状态。

