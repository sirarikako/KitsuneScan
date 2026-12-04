# 本地 AI 引擎拆分与跨仓接入方案（已敲定执行版）

> **文档性质**：本文件为实施前的**定稿执行方案**（存放于独立分支 `docs/tmp-engine-integration-plan`，本次仅更新方案，尚未改动现有正式文档或业务代码）。所有前置设计分歧均已确认；后续各步骤正式落地后，移除本临时文件。

## 0. 基线、前序核查与已确认决策汇总

### 0.1 仓库与分支基线（2026-12-04）

| 仓库 | `main` 基线 | 未合并 PR / 分支 | 当前状态 |
|---|---|---|---|
| `sirarikako/KitsuneScan`（主仓） | `48895a0` | PR #13 `docs/v0.2.1-restoration-engine`（OPEN）<br/>`docs/tmp-engine-integration-plan`（本临时方案分支） | 工具链：Gradle `9.9.2`、AGP `9.5.3`（内置 Kotlin）、Kotlin `2.4.21`、`compileSdk 37.1`、`targetSdk 37`、`minSdk 36`、JVM `17`、CI JDK `21`。AI 层仅有 `RestorationEngine` / `RestorationCoordinator` 与 Debug Mock。 |
| `sirarikako/KitsuneScan.Lab.Android`（实验仓） | `16b4418` | PR #4 `refactor/lib-android-delivery`（DRAFT，`consumer` CI 失败） | 工具链：单 `:app` 模块，AGP `8.7.3`、Kotlin `2.0.21`、`compileSdk 35`、`minSdk 33`、NDK `27.2.12479018`、OpenCV `4.11.0`、ORT CPU `1.22.0` / `-PlabQnn` 切换 ORT QNN `1.23.2`。 |

### 0.2 已确认决策清单（2026-12-04 确认完毕）

| 事项 | 已敲定结论 |
|---|---|
| **仓库与交付架构** | **双仓分离 + `git submodule` 钉死验收 Tag + 源码编译**：`Lab.Android` 独立维护 `:engine-android`（唯一算法源码）、`:lab-tools` 与实验 `:app`；主仓通过 `external/engine` 钉死 `engine-vX.Y.Z` tag，仅挂载 `:engine`（`external/engine/engine-android`）编译源码，不发 Maven 包。 |
| **输出尺寸对齐契约** | **`restore()` 返回图像宽高无条件等于输入原图（L1 几何图）宽高，不设任何开关**；内部重采样还原组件命名为 `OutputGrid.restoreToInput`（与 P2 原卷保护边界 `ContentProtection` 区分）；Lab `:app` 统一改调 `restore()`。 |
| **Lab Draft PR #4 处置** | **已获授权**：启动 Lab 侧实施时，关闭 `KitsuneScan.Lab.Android` 的 Draft PR #4 并注明由拆分后的新系列 PR 取代，**保留 `refactor/lib-android-delivery` 分支不删除**；其中 OpenCV `4.11.0` → `4.12.0` 拆为独立升级 PR。 |
| **主仓 PR #13 协调方式** | **直接修改 PR #13（`docs/v0.2.1-restoration-engine`）**：直接在 PR #13 分支上将 GitHub Packages Maven / 跨仓 Token 条款替换为 `git submodule` 钉死 `engine-v*` tag + `:engine` 源码编译方案，无需等合并后再提二次补丁文档 PR。 |
| **双仓环境挂载核查** | `gh api` 已确认账号对两仓均具 `admin/push` 权限；**但当前已运行会话容器在启动时仅挂载了主仓，实测对 `Lab.Android` 执行 `git push --dry-run` 仍返回 `HTTP 403`**（主仓 `git push --dry-run` 正常通过）。原因：项目追加的仓库资源会在**新开会话容器启动时**自动克隆并写入受限 Git 推送凭据。因此：主仓 PR #13 可在当前或新会话处理；涉及向 `Lab.Android` 推送分支与操作 PR 的步骤需在**新开会话**中执行。 |

### 0.3 前序 Proposal（v2）修订留痕

前序 Artifact `engine_split_proposal.md` 的 v2 初稿存在三处滞后，均已在本方案修正：
1. 补入“从 `Lab main@16b4418` 重开独立分支、关闭 PR #4 但保留分支”以及“剥离 OpenCV `4.11.0` → `4.12.0` 为独立升级 PR”；
2. 纠正第 3 轮曾误提的 `restoreInputGrid` 开关化想法，确立无条件返回输入尺寸契约与 `OutputGrid.restoreToInput` 命名；
3. 明确直接修订主仓 PR #13 的具体文件范围，以及对齐主仓 AGP `9.5.3` 内置 Kotlin 模式与 API 36 `x86_64` 模拟器 ABI 的技术要求。

---

## 1. 核心架构设计

1. **双仓职责边界**：
   - `KitsuneScan.Lab.Android` 独立维护**正式引擎库 + 实验工具模块 + 独立实验 App**，是本地复原算法（预处理、尺度适配、分块、ORT/QNN 调度、JNI 融合、输出网格还原）的**唯一源码位置**。
   - `KitsuneScan` 主仓库不复制引擎算法源码，只保留领域接口 `RestorationEngine`、任务协调器 `RestorationCoordinator` 及连接引擎库的薄适配层 `LocalRestorationAdapter`。
2. **跨仓交付：`git submodule` 钉死验收 Tag + 源码编译**：
   - 不发 GitHub Packages Maven 包，不配置跨仓 Packages Token / PAT，也不维护独立的 `consumer-smoke` / `consumer-main-baseline` 工程。
   - 主仓库通过 `external/engine` 子模块指向 `KitsuneScan.Lab.Android` 上**已完成真机验收的 `engine-vX.Y.Z` tag**（每个 tag 必须对应 Lab 仓内 `docs/releases/engine-vX.Y.Z.md` 验收档案，已发布 tag 不得覆盖）。
   - 主仓库 `settings.gradle.kts` 仅挂载引擎库子目录，不引入实验工具或 Lab App：
     ```kotlin
     include(":engine")
     project(":engine").projectDir = file("external/engine/engine-android")
     ```
   - 主仓库自身的 Debug / Release 构建、R8 规则验证、API 36 模拟器测试与最终 APK Native 16 KiB 检查直接承担真实消费者门禁。
   - **可演进性**：业务层仅依赖 `RestorationEngine` 与引擎公开 API；未来若确需改为预编译 AAR 分发，只需替换 Gradle 依赖声明，适配层无需重写。

```mermaid
flowchart LR
  subgraph Lab["KitsuneScan.Lab.Android（独立仓库）"]
    ENG[":engine-android<br/>com.kitsunescan.restoration"] --> TOOLS[":lab-tools<br/>诊断 ZIP / 基准测试"]
    TOOLS --> LABAPP[":app<br/>独立实验 App"]
    ENG --> LABAPP
    ENG -->|"实机验收后打 tag<br/>engine-vX.Y.Z"| TAG(("engine-vX.Y.Z"))
  end
  subgraph Main["KitsuneScan（主仓库）"]
    TAG -->|"git submodule 钉死 tag"| SUB[":engine<br/>external/engine/engine-android"]
    SUB --> ADP["LocalRestorationAdapter<br/>（L1 Bitmap ↔ AssetStore）"]
    ADP --> RE["RestorationEngine"] --> COORD["RestorationCoordinator"]
  end
```

---

## 2. `KitsuneScan.Lab.Android` 内部结构与契约规范

### 2.1 Gradle 模块划分

```text
KitsuneScan.Lab.Android/
├─ engine-android/        正式 Android 引擎库（主仓唯一挂载模块）
│                         namespace / package: com.kitsunescan.restoration
│                         含 CMake JNI blend、ORT、OpenCV、consumer-rules.pro
├─ lab-tools/             实验专用库（不挂载到主仓）
│                         DiagnosticExport（画质诊断 ZIP）、RepeatBenchmark 等
├─ app/                   独立实验 App（依赖 :engine-android 与 :lab-tools）
│                         实验 UI、基础最长边解码实验、模型/加密包导入
├─ scripts/               verify_native.py（ELF/ZIP 16 KiB 检查）、synthetic_fixtures.py 等
└─ docs/
   ├─ ENGINE_DELIVERY.md  引擎交付、Tag 门禁与验收规范
   ├─ QNN_LICENSE_REVIEW.md
   └─ releases/<tag>.md   各 engine-vX.Y.Z 版本的实机验收档案
```

### 2.2 构建工具链、Flavor 与 ABI 约定

- **工具链对齐主仓**：升级为 Gradle `9.9.2`、AGP `9.5.3`（采用 AGP 9 内置 Kotlin 支持，不声明旧版 `org.jetbrains.kotlin.android` 插件，避免主仓 `include(":engine")` 时插件冲突）、Kotlin `2.4.21`、`compileSdk 37.1`、JVM target `17`、CI JDK `21`。`:engine-android` 的 `minSdk` 保持 `33`（兼容实验设备且满足主仓 `minSdk 36` 合并要求）；子模块 `build.gradle.kts` 不硬编码插件版本号、不包含 Maven 发布逻辑。
- **QNN 运行时隔离**：在 `:engine-android` 中用 Product Flavor（维度 `runtime`）替代全局属性 `-PlabQnn`：
  - `standard`：`com.microsoft.onnxruntime:onnxruntime-android:1.22.0`
  - `qnnExperimental`：`com.microsoft.onnxruntime:onnxruntime-android-qnn:1.23.2`（严格约束 `qnn-runtime` 版本；在再分发许可未确认前仅限 Lab 实验使用，主仓通过 `missingDimensionStrategy("runtime", "standard")` 固定只选 `standard`）。
- **ABI 兼容**：
  - `qnnExperimental` 仅构建 `arm64-v8a`；
  - `standard` 支持 `arm64-v8a` 与 `x86_64`（保障主仓与 Lab 的 API 36 `x86_64` 模拟器仪器测试正常运行）；
  - 正式生产 Release APK 与固定签名真机 Debug APK 由宿主 App 按构建类型/工作流收缩为仅 `arm64-v8a`，不在库层写死全局 ABI 过滤。

### 2.3 公开 API、元数据与实验隔离

- **命名清理**：正式库包名统一为 `com.kitsunescan.restoration`，移除公开 API 中的 `com.kitsunescan.lab` 与 `LabResult` 命名；内部实现（`Engine`、`Tiles`、`TileBlend`、`NativeBlend`、`SessionCache` 等）全部收紧为 `internal`。
- **稳定公开契约**：
  - 配置与模型：`ModelPackage`（含 SHA-256 校验与 `ModelCapabilities`）、`ProcessingProfile`（含 `profileId`、`profileVersion`、`schemaVersion`）、`RuntimeConfig`（后端选择 `AUTO`/`EXPLICIT`、`BackendRequest`、线程数、Session 复用、`nativeLibraryDir`）。
  - 执行器：`AndroidRestorationEngine`（线程安全串行化 `restore` / `releaseSession` / `signal(LifecycleSignal)` / `close`，内置默认 120 秒空闲自动释放且不打断在途 Native 调用，严禁进度回调重入或释放引擎）。
  - 输出与可追溯元数据：`RestorationOutput` 携带正式复原 `Bitmap`、`EffectiveConfig`（不可变实际生效参数快照）、`ExecutionMetadata`（`requestedBackend`、`actualBackend`、实际 EP 算子统计、整次回退原因 `wholeRunFallbackReason`、`mixedExecution`、采样验证范围 `verificationScope`），以及 `engineId`、`engineVersion`、`pipelineVersion`（未冻结时为 `null`）、`pipelineVariant`。
- **实验旋钮隔离**：定义 `@RequiresOptIn` 注解 `@ExperimentalRestorationApi`，将 `BlendMode.CLASSIC` 对照、采样步长 `sampleEvery`、中间诊断图像捕获（`model_input` / `score` / 未缩回的推理分辨率 `ai_raw`）及未冻结缩放实验入口限定在 Opt-in 扩展或诊断回调内。主仓不启用该注解，从编译期隔离实验参数。

### 2.4 输入输出网格对齐契约（强制规则，无开关）

1. **输出尺寸恒等于输入尺寸**：
   - `AndroidRestorationEngine.restore(model, source, ...)` 接收调用方持有的原尺寸图像（主仓侧为 L1 原尺寸几何基线 `Bitmap`，引擎只读不修改、不回收 `source`）。
   - **返回给调用方的正式复原 `Bitmap` 宽高必须始终严格等于 `source.width × source.height`**，不设任何开关。
2. **禁止库内静默降采样**：
   - 库内不提供 `maxEdge` 预缩小逻辑（“基础图像最长边”仅保留在 Lab 实验 App 解码输入阶段）；若目标推理分辨率超出像素上限（当前 `12,000,000` 像素），直接抛异常明确失败。
3. **重命名与边界区分**：
   - 当 `profile.scale > 1.0`（如 1.5× / 2× / 2.5×）时，引擎内部放大推理后调用确定性网格还原组件 **`OutputGrid.restoreToInput(...)`** 缩回 `source.width × source.height`，并在 `EffectiveConfig.mapping` 中记录推理缩放比例与像素中心约定。
   - `ContentProtection` 名称专用于 `IMAGE_PIPELINE.md`（PR #13）定义的 P2 原卷内容保护子模块边界，不与网格缩放还原混用。
4. **Lab 实验 App 行为统一**：
   - Lab `:app` 统一调用正式 `AndroidRestorationEngine.restore()`，单张保存的结果 PNG 为输入尺寸（与正式 App 一致），并在 Lab `README.md` 记录该变更。
   - 推理分辨率下的 `model_input.png`、`ai_raw.png`、`score.png` 继续通过诊断接口保留在诊断导出 ZIP 内（连同 `base_original.png` 与 `metadata.json`）。
5. **后续独立实验项**：
   - 缩回输入网格时的插值算法（当前 Bicubic / Lanczos4 对比 OpenCV `INTER_AREA`）留作独立画质实验，基于合成基准与真机样本验证后再决定，不在重构 PR 中顺手改动算法。

---

## 3. 主仓库 `KitsuneScan` 侧修订与接入设计

### 3.1 直接修订主仓 PR #13（`docs/v0.2.1-restoration-engine`）的具体范围

保留 PR #13 已完成的算法规范、配置分层、版本体系、L2 流水线、执行元数据与品质测试要求，仅将其中的 **GitHub Packages Maven 交付假设**与模块命名统一修订为定稿方案：

- **`docs/ARCHITECTURE.md`**：
  - 将 `Lib.Android` 模块表述对齐为 `Lab.Android` 内的 `:engine-android`（主仓通过 `external/engine/engine-android` 挂载为 `:engine`）；
  - 将“通过固定 Maven 版本消费已验收 AAR / GitHub Packages / `packages: read` / classic PAT `read:packages` / `gpr.user` / `MavenLocal`”全部替换为：**主仓通过 `external/engine`（`git submodule`）钉死已完成真机验收的 `engine-vX.Y.Z` tag，仅挂载 `:engine` 从源码编译；`android.yml` 与 `fixed-debug-apk.yml` 开启 `submodules: true` 并强校验子模块指向 `engine-v*` tag 及对应 `docs/releases/<tag>.md` 验收记录；本地联调可临时切换子模块分支但禁止合入 `main`**；
  - 将“库允许不同构建工具链 + 启用 R8 的独立消费者验证”更新为：**Lab 构建工具链对齐主仓（Gradle `9.9.2` / AGP `9.5.3` 内置 Kotlin / Kotlin `2.4.21` / `compileSdk 37.1`），提供 `consumer-rules.pro`，由 Lab Release/R8 测试与主仓真实集成构建直接验证 JNI/反射与全部宿主 ELF 16 KiB 对齐**。
- **`docs/IMAGE_PIPELINE.md`**：
  - 明确区分“后处理（预留可选 P2 `ContentProtection` 边界）”与“输出尺寸/坐标标准化及校验（`OutputGrid.restoreToInput` 强制还原至 L1 输入网格）”，统一引擎模块表述。
- **`docs/MODEL_MANAGEMENT.md`**：
  - 将“制品兼容 / 固定制品”表述对齐为 `engine-android` 版本（`engineVersion`，对应固定 `engine-vX.Y.Z` tag）及其声明支持的各独立 `schemaVersion`、`profileId/profileVersion` 与 `pipelineVersion`。
- **`docs/TEST_PLAN.md`**：
  - 将“验证正式 App 可独立获取固定 Maven 制品并构建”及“主仓 CI 验证固定 Maven 版本的真实跨仓解析及认证”替换为：**验证主仓 CI（普通 Android CI 与固定签名 Debug 工作流）拉取固定 tag 子模块、校验 `engine-vX.Y.Z` tag 与 `docs/releases/<tag>.md` 验收档案、仅编译 `:engine`（不依赖 `:lab-tools` 或 Lab `:app`）并完成模拟器与 APK Native 门禁**。

### 3.2 阶段 03 适配层与协调器改造

- **本地引擎适配器**（`LocalRestorationAdapter`）：
  1. 根据请求锁定的页面与几何版本准备 **L1 原尺寸几何基线 `Bitmap`**（不含 L4 用户视觉调整滤镜，修正阶段 01 Mock 直接传 L0 `sourceAssetId` 的简化做法）；
  2. 在串行后台线程调用 `AndroidRestorationEngine.restore(...)`，映射分块进度事件 `RestorationEvent.Progress(completed, total)`；
  3. 取消协程时置位 `cancelled()`，等待在途 Native 分块安全返回后回收临时图像，不向外发布已取消结果；
  4. 校验返回宽高严格等于 `snapshot.geometry.width × snapshot.geometry.height`，提交至 `AssetStore`，并将 `EffectiveConfig` + `ExecutionMetadata` 写入版本化的 `RestorationRow.configJson` 与 `actualBackend`。
- **`RestorationCoordinator` Session 生命周期改造**：
  - 移除阶段 01 每次 `process()` 在 `finally` 中立即调用 `engine.release()` 的逻辑；改为复用 `AndroidRestorationEngine` 实例（由库内部管理 120s 空闲超时释放，并由 App 在后台空闲、内存压力、模型切换/删除时发送生命周期信号或主动释放）。
- **合入主仓 `main` 的三项前置门槛**（未满足前主仓 `main` 保持接口 + Debug/Test Mock，Release 不含 Mock）：
  1. Lab 冻结首个非空 `pipelineVersion`，打出 `engine-v1.0.0` tag 并提交 `docs/releases/engine-v1.0.0.md` 真机品质/耗时/内存验收档案；
  2. 模型包配置解析与主仓 `MODEL_MANAGEMENT.md` Schema 对齐；
  3. `standard`（CPU ORT）在目标真机满足可用基线，或 QNN 再分发许可审查与真机 HTP 验收均已正式确认。

---

## 4. 分步执行计划（定稿顺序）

> **执行环境说明**：步骤 1 只涉及主仓 `sirarikako/KitsuneScan`，当前容器与新开会话均可执行；步骤 2～5 涉及操作 `sirarikako/KitsuneScan.Lab.Android`（含关闭 PR #4、推送分支与创建 PR），需在**新开会话**中执行以使项目追加的 `Lab.Android` 挂载与推送凭据生效。

| 步骤 | 目标仓库 | 操作 / PR 范围 | 关键验收门禁 |
|---:|---|---|---|
| **1** | `KitsuneScan` | **直接更新开放中的 PR #13（`docs/v0.2.1-restoration-engine`）**：按 3.1 节修订 `ARCHITECTURE.md`、`IMAGE_PIPELINE.md`、`MODEL_MANAGEMENT.md`、`TEST_PLAN.md` 及 PR 说明，统一为 submodule 钉死 tag + `:engine` 源码编译契约。 | 核对 diff 仅含上述文档修订，不改业务代码或 Room Schema；等待你审阅合并 PR #13。 |
| **2** | `Lab.Android` | **前置关闭 Draft PR #4（保留原分支）+ 提交 Lab PR A（模块拆分与包名规范化）**：基于 `main@16b4418`，以 `1dd6b6b` 为基础拆出 `:engine-android`、`:lab-tools`、`:app`，引擎包名迁至 `com.kitsunescan.restoration`（零算法改动）。 | 现有全部单测、合成模型测试通过，输出零变化；不含依赖升级或行为修改。 |
| **3** | `Lab.Android` | **Lab PR B（工具链对齐、QNN Flavor 化与 16 KiB 门禁）**：升级 Gradle `9.9.2` / AGP `9.5.3`（内置 Kotlin）/ Kotlin `2.4.21` / `compileSdk 37.1` / JDK `21`；以 `standard` / `qnnExperimental` flavor 替代 `-PlabQnn`；合入 `verify_native.py`、精简版 `docs/ENGINE_DELIVERY.md`、`docs/QNN_LICENSE_REVIEW.md` 与 `consumer-rules.pro`。 | CI 同时覆盖 `standard`（含 `x86_64` 模拟器 smoke）与 `qnnExperimental` 构建及 ELF/ZIP 16 KiB 对齐检查。 |
| **4** | `Lab.Android` | **Lab PR C（OpenCV `4.11.0` → `4.12.0` 独立升级）**：修复 OpenCV 4.11 自带 `libc++_shared.so` 的 4 KiB 段对齐问题。 | PC 4.11 fixtures 对照通过，ELF 16 KiB 全绿；明确记录引擎依赖升级及“真机画质/性能待验收”。 |
| **5** | `Lab.Android` | **Lab PR D（正式引擎契约、输出网格强制对齐与 Lab App 接入）**：实现 `AndroidRestorationEngine`、120s 空闲释放、执行元数据、`OutputGrid.restoreToInput` 强制输入尺寸返回、`@ExperimentalRestorationApi` 隔离；Lab `:app` 改走 `restore()` 并更新诊断导出与 `README.md`。 | 1× / 1.5× / 2× / 2.5× 输出尺寸恒等于输入尺寸契约测试、自动回退/严格模式测试、取消与空闲释放测试全部通过。 |
| **6** | `KitsuneScan` | **主仓阶段 03 子模块挂载与适配层接入 PR**（待首个验收 tag `engine-v1.0.0` 就绪后合入 `main`；同时清理 `docs/tmp-engine-integration-plan` 临时分支）：挂载 `external/engine`、接入 `:engine`（`standard`）、实现 `LocalRestorationAdapter`、改造 `RestorationCoordinator` 生命周期、补齐 CI tag 门禁与 APK 16 KiB / ABI / R8 检查。 | 更新 `IMPLEMENTATION_PROGRESS.md`，附完整 CI 结果与真实设备验收报告。 |

> [!WARNING]
> **合规红线**：在 STRnet2/STRAIDR 权重与 QNN Runtime 再分发许可未获明确确认前，公开仓库、子模块默认构建变体、APK 与 Release 严禁内置模型权重或公开发布 QNN 运行时；模型包继续由用户本地手动导入。
