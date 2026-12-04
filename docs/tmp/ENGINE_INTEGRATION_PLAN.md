# 本地 AI 引擎拆分与跨仓接入方案（临时整理稿）

> **文档性质**：本文件为实施前的**临时方案整理稿**（存放于独立分支 `docs/tmp-engine-integration-plan`，不修改现有 `docs/` 基准文档，也不覆盖未合并 PR）。待后续各步骤正式落地时，按 `AGENTS.md` 将最终契约合入正式专题文档并移除本临时文件。

## 0. 基线核查与前序 Proposal 差异说明

### 0.1 仓库与分支基线（2026-12-04）

| 仓库 | `main` 基线 | 未合并 PR / 分支 | 当前状态 |
|---|---|---|---|
| `sirarikako/KitsuneScan`（主仓） | `48895a0` | PR #13 `docs/v0.2.1-restoration-engine`（OPEN） | 工具链：Gradle `9.9.2`、AGP `9.5.3`（内置 Kotlin）、Kotlin `2.4.21`、`compileSdk 37.1`、`targetSdk 37`、`minSdk 36`、JVM `17`、CI JDK `21`。AI 层仅有 `RestorationEngine` / `RestorationCoordinator` 与 Debug Mock。 |
| `sirarikako/KitsuneScan.Lab.Android`（实验仓） | `16b4418` | PR #4 `refactor/lib-android-delivery`（DRAFT，`consumer` CI 失败） | 工具链：单 `:app` 模块，AGP `8.7.3`、Kotlin `2.0.21`、`compileSdk 35`、`minSdk 33`、NDK `27.2.12479018`、OpenCV `4.11.0`、ORT CPU `1.22.0` / `-PlabQnn` 切换 ORT QNN `1.23.2`。 |

### 0.2 对前序 `engine_split_proposal.md`（v2）的核查结论

前序会话 Artifact `engine_split_proposal.md` 停留在第 2 轮（v2 初稿），**并非最新状态**，遗漏了后续讨论敲定的三项关键内容及代码库核对结果：

1. **遗漏 Lab Draft PR #4 的处置方式与 OpenCV 升级拆分**（第 3 轮敲定）：
   - v2 初稿仍写“将 PR #4 拆成 2～3 个小 PR”，且未识别隐藏在重构提交中的依赖升级。
   - 最新方案改为：**从 `Lab.Android` 最新 `main@16b4418` 新开独立分支按序推进**，只挑选/重写 PR #4 中有价值的部分；PR #4 在获准后标记为 superseded 关闭（保留原分支备查）。同时将 PR #4 中混入的 **OpenCV `4.11.0` → `4.12.0` 升级**剥离为独立 PR，补齐 PC fixtures 对照与版本/验收记录。
2. **遗漏正式输出尺寸强制对齐契约**（第 4 轮纠正并敲定）：
   - 第 3 轮曾误提议“将 `restoreInputGrid` 做成默认关闭的开关”，第 4 轮已纠正：**正式接口 `restore()` 返回的复原图宽高必须无条件等于输入原图宽高，绝不提供关闭开关**；重采样回输入网格的内部组件重命名为 `OutputGrid.restoreToInput`（避免与 P2 原卷保护边界 `ContentProtection` 混淆）；Lab 实验 App 统一改调 `restore()`。
3. **遗漏与主仓开放 PR #13 及现有源码的衔接细节**：
   - 主仓 PR #13（`docs/v0.2.1-restoration-engine`）在唯一源码归属、版本体系、L1 尺寸对齐、元数据记录、Coordinator Session 生命周期改造上与本方案完全一致，但其跨仓交付章节仍按早期设想写为 **GitHub Packages Maven 制品消费**。需按 `AGENTS.md` 先报告协调，避免覆盖 PR #13 改动。

---

## 1. 核心架构决策（已敲定）

1. **双仓职责分离，算法唯一来源**：
   - `KitsuneScan.Lab.Android` 独立维护**正式引擎库 + 实验工具模块 + 独立实验 App**，作为本地复原算法（预处理、尺度适配、分块、ORT/QNN 调度、JNI 融合、输出网格还原）的**唯一源码仓库**。
   - `KitsuneScan` 主仓库不复制引擎算法源码，只保留领域接口 `RestorationEngine`、任务协调器 `RestorationCoordinator` 及连接引擎库的薄适配层。
2. **跨仓交付采用 `git submodule` 钉死验收 Tag + 源码编译**：
   - 不发 GitHub Packages Maven 包，不维护跨仓 Packages Token / PAT，也不维护独立的 `consumer-smoke` / `consumer-main-baseline` 工程。
   - 主仓库通过 `external/engine` 子模块指向 `KitsuneScan.Lab.Android` 上**已完成真机验收的 `engine-vX.Y.Z` tag**（每个 tag 必须对应 Lab 仓内 `docs/releases/engine-vX.Y.Z.md` 验收记录）。
   - 主仓库 `settings.gradle.kts` 仅挂载引擎库子目录，不引入实验工具或 Lab App：
     ```kotlin
     include(":engine")
     project(":engine").projectDir = file("external/engine/engine-android")
     ```
   - 主仓库自身的 Debug / Release 构建、R8 压缩、API 36 模拟器测试与 Native 16 KiB 检查直接充当最真实的消费者验证。
   - **可替换性**：上层业务只依赖主仓 `RestorationEngine` 与引擎公开契约；未来若需改为预编译 AAR 分发，仅需调整 Gradle 依赖配置，适配层无需重写。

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

- **工具链对齐主仓**：升级为 Gradle `9.9.2`、AGP `9.5.3`（使用 AGP 9 内置 Kotlin 支持，不再声明旧版 `org.jetbrains.kotlin.android` 插件，避免主仓 `include(":engine")` 时插件冲突）、Kotlin `2.4.21`、`compileSdk 37.1`、JVM target `17`、CI JDK `21`。`:engine-android` 的 `minSdk` 保持 `33`（兼容实验设备且满足主仓 `minSdk 36` 合并要求）；子模块 `build.gradle.kts` 不硬编码插件版本号、不包含 Maven 发布逻辑。
- **QNN 运行时隔离**：在 `:engine-android` 中用 Product Flavor（维度 `runtime`）替代全局属性 `-PlabQnn`：
  - `standard`：`com.microsoft.onnxruntime:onnxruntime-android:1.22.0`
  - `qnnExperimental`：`com.microsoft.onnxruntime:onnxruntime-android-qnn:1.23.2`（严格约束 `qnn-runtime` 版本；在再分发许可未确认前仅限 Lab 实验使用，主仓通过 `missingDimensionStrategy("runtime", "standard")` 固定只选 `standard`，确认合规与真机验收前不打包 QNN）。
- **ABI 兼容**：
  - `qnnExperimental` 仅构建 `arm64-v8a`；
  - `standard` 支持 `arm64-v8a` 与 `x86_64`（保障主仓与 Lab 的 API 36 `x86_64` 模拟器仪器测试正常运行）；
  - 正式生产 Release APK 与固定签名真机 Debug APK 由宿主 App 按构建类型/工作流收缩为仅 `arm64-v8a`，不在库层写死全局过滤。

### 2.3 公开 API、元数据与实验隔离

- **命名清理**：正式库包名统一为 `com.kitsunescan.restoration`，移除公开 API 中的 `com.kitsunescan.lab` 与 `LabResult` 命名；内部实现（`Engine`、`Tiles`、`TileBlend`、`NativeBlend`、`SessionCache` 等）收紧为 `internal`。
- **稳定公开契约**：
  - 配置与模型：`ModelPackage`（含 SHA-256 校验与 `ModelCapabilities`）、`ProcessingProfile`（含 `profileId`、`profileVersion`、`schemaVersion`）、`RuntimeConfig`（后端选择 `AUTO`/`EXPLICIT`、`BackendRequest`、线程数、Session 复用、`nativeLibraryDir`）。
  - 执行器：`AndroidRestorationEngine`（线程安全串行化 `restore` / `releaseSession` / `signal(LifecycleSignal)` / `close`，内置默认 120 秒空闲自动释放且绝不打断在途 Native 调用，严禁进度回调重入或释放引擎）。
  - 输出与可追溯元数据：`RestorationOutput` 携带正式复原 `Bitmap`、`EffectiveConfig`（不可变实际生效参数快照）、`ExecutionMetadata`（`requestedBackend`、`actualBackend`、实际 EP 算子统计、整次回退原因 `wholeRunFallbackReason`、`mixedExecution`、采样验证范围 `verificationScope`），以及 `engineId`、`engineVersion`、`pipelineVersion`（未冻结时为 `null`）、`pipelineVariant`。
- **实验旋钮隔离**：定义 `@RequiresOptIn` 注解 `@ExperimentalRestorationApi`，将 `BlendMode.CLASSIC` 对照、采样步长 `sampleEvery`、中间诊断图像捕获（`model_input` / `score` / 未缩回的推理分辨率 `ai_raw`）及未冻结缩放实验入口限定在 Opt-in 扩展或诊断回调内。主仓不启用该注解，从编译期杜绝误依赖实验参数。

### 2.4 输入输出网格对齐契约（强制规则，无开关）

1. **输出尺寸恒等于输入尺寸**：
   - `AndroidRestorationEngine.restore(model, source, ...)` 接收调用方持有的原尺寸图像（主仓侧为 L1 原尺寸几何基线 `Bitmap`，引擎只读不修改、不回收 `source`）。
   - **返回给调用方的正式复原 `Bitmap` 宽高必须始终严格等于 `source.width × source.height`**，不设任何开关（满足主仓 `IMAGE_PIPELINE.md`“仅对齐的复原版本可渲染；未对齐结果不静默拉伸”的硬性要求）。
2. **禁止库内静默降采样**：
   - 库内不提供 `maxEdge` 预缩小逻辑（“基础图像最长边”仅保留在 Lab 实验 App 解码输入阶段）；若目标推理分辨率超出像素上限（当前 `12,000,000` 像素），直接抛异常明确失败。
3. **重命名与边界区分**：
   - 当 `profile.scale > 1.0`（如 1.5× / 2× / 2.5×）时，引擎内部放大推理后调用确定性网格还原组件 **`OutputGrid.restoreToInput(...)`** 缩回 `source.width × source.height`，并在 `EffectiveConfig.mapping` 中记录推理缩放比例与像素中心约定。
   - 原 PR #4 中的类名 `ContentProtection` 不再用于网格缩放还原，留给 `IMAGE_PIPELINE.md`（PR #13）定义的 P2 原卷内容保护子模块边界。
4. **Lab 实验 App 行为统一**：
   - Lab `:app` 改为调用正式 `AndroidRestorationEngine.restore()`，单张保存的结果 PNG 统一为输入尺寸（与正式 App 所见一致），并在 Lab `README.md` 明确记录该变化。
   - 推理分辨率下的 `model_input.png`、`ai_raw.png`、`score.png` 继续通过诊断接口保留在诊断导出 ZIP 内（连同 `base_original.png` 与 `metadata.json`），供离线画质分析。
5. **后续独立实验项**：
   - 缩回输入网格时的插值算法（当前沿用放大插值 Bicubic / Lanczos4，对比 OpenCV `INTER_AREA` 抗锯齿/抗摩尔纹效果）留作独立画质实验，基于合成基准与真机样本对比后再决定，不在重构 PR 中顺手改动算法。

---

## 3. 主仓库 `KitsuneScan` 侧适配与准入规则

### 3.1 适配层与协调器改造（阶段 03）

- **本地引擎适配器**（`app/.../engine/ai/LocalRestorationAdapter.kt` 或 `onnx/StrnetRestorationEngine.kt`）：
  1. 读取请求锁定的页面与几何版本，渲染/获取 **L1 原尺寸几何基线 `Bitmap`**（注意：当前阶段 01 `RestorationCoordinator.kt` 传入的 `snapshot.page.sourceAssetId` 是 L0 原图，阶段 03 须确保送入本地引擎的是应用 L1 几何变换后、不含 L4 用户滤镜的原尺寸基线图）；
  2. 在串行后台线程执行 `AndroidRestorationEngine.restore(...)`，将分块进度映射为 `RestorationEvent.Progress(completed, total)`；
  3. 协程取消时置位 `cancelled()`，等待当前在途 Native 分块安全结束后回收临时图像，不发布已取消结果；
  4. 校验输出尺寸与 `snapshot.geometry.width × snapshot.geometry.height` 完全一致，写入 `AssetStore` 生成输出资产，并将 `EffectiveConfig` 与 `ExecutionMetadata` 写入版本化的 `RestorationRow.configJson` 与 `actualBackend`（按 PR #13 `DATA_DESIGN.md` 扩展 `RestorationResult`）。
- **`RestorationCoordinator` Session 生命周期改造**：
  - 移除当前阶段 01 为 Mock 编写的“每次 `process()` 在 `finally` 中立即调用 `engine.release()`”逻辑，避免每页推理都销毁重建 ORT Session；
  - 改为由 `AndroidRestorationEngine` 内部管理同模型兼容配置下的 Session 复用与 120 秒空闲超时释放，并由 App 在进入后台空闲、收到系统 `onTrimMemory` 资源压力、切换/删除模型时主动通知释放。

### 3.2 子模块门禁与主仓合入前置条件

- **CI Tag 校验门禁**：主仓 CI 开启 `submodules: true`，并增加校验脚本确认：
  1. `external/engine` 当前 commit 精确指向 `KitsuneScan.Lab.Android` 的 `engine-vX.Y.Z` 格式 tag；
  2. `external/engine/docs/releases/engine-vX.Y.Z.md` 存在且包含完整的版本、模型/依赖哈希及实机验收记录。
  （本地调试可将 `external/engine` 临时切至 Lab 分支联调，但禁止合入主仓 `main`。）
- **接入主仓 `main` 的三项前置门槛**（未满足前主仓 `main` 保持接口 + Debug/Test Mock，Release 不含 Mock）：
  1. Lab 完成算法规范冻结（确定首个非空 `pipelineVersion`），打出 `engine-v1.0.0` tag 并提交真机品质/耗时/内存验收档案；
  2. 模型包配置解析与主仓 `MODEL_MANAGEMENT.md` Schema 完全对齐；
  3. `standard`（CPU ORT）在目标真机上满足可用标准，或 QNN 再分发许可审查与真机 HTP 验收均已正式确认。

---

## 4. 现有 PR 协调与分步实施计划

### 4.1 现有未合并 PR 处置

1. **Lab 仓 Draft PR #4（`refactor/lib-android-delivery`）**：
   - **处置建议**：不直接在原分支上交互式 rebase 修补；待用户确认后关闭 PR #4 并注明由下述拆分后的系列 PR 取代，**保留原分支不删除**。
   - **取舍清单**：
     - **复用/挑选**：`1dd6b6b`（纯目录拆分抽库，零算法改动）、`verify_native.py` 及对应测试（ELF PT_LOAD 16 KiB 对齐与 C++ 运行时检查）、`QNN_LICENSE_REVIEW.md`；
     - **参考重写**：`RestorationContract.kt` / `SessionCache.kt` / `Backend.kt` 中的串行与空闲释放锁设计、首块 EP 验证、`ExecutionMetadata` 与错误回退边界（按 `com.kitsunescan.restoration` 包名与 `@ExperimentalRestorationApi` 重新组织）；
     - **明确移除**：Maven `publishing`、GitHub Packages 仓库配置、`consumer-smoke`、`consumer-main-baseline`、`engine-delivery.yml`、`pc-experiment.yml`。
2. **主仓开放 PR #13（`docs/v0.2.1-restoration-engine`）**：
   - **重叠说明**：PR #13 修改了 `ARCHITECTURE.md`、`DATA_DESIGN.md`、`IMAGE_PIPELINE.md`、`MODEL_MANAGEMENT.md`、`TEST_PLAN.md`。除跨仓交付通道写成 GitHub Packages Maven 外，其余引擎架构、配置分层、版本规则、L2 流水线、元数据与验收要求均与本方案一致。
   - **协调方式**：遵循 `AGENTS.md` 不覆盖已有改动原则，待 PR #13 审阅合并后（或经用户指定直接在 PR #13 分支修订），单独提交一个小范围文档修订 PR，将 Maven / Packages Token 相关条款替换为 `git submodule` 钉死 `engine-v*` tag + `:engine` 源码编译。

### 4.2 分步 PR 路线（每步独立分支、独立 PR、独立验证）

| 顺序 | 目标仓库 | PR 范围 | 关键验收要求 |
|---:|---|---|---|
| **1** | `Lab.Android` | **模块拆分与包名规范化（零算法改动）**：基于 `main@16b4418`，以 `1dd6b6b` 为基础拆出 `:engine-android`、`:lab-tools`、`:app`；引擎包名迁至 `com.kitsunescan.restoration`。 | 单测、合成模型测试与现有输出完全一致；不包含依赖升级或行为修改。 |
| **2** | `Lab.Android` | **工具链对齐、QNN Flavor 化与 16 KiB 门禁**：升级至 Gradle `9.9.2` / AGP `9.5.3`（内置 Kotlin）/ Kotlin `2.4.21` / `compileSdk 37.1` / JDK `21`；改用 `standard` / `qnnExperimental` flavor；合入 `verify_native.py` 与 `consumer-rules.pro`。 | CI 同时覆盖 `standard`（含 `x86_64` 模拟器 smoke）与 `qnnExperimental` 构建、ELF 16 KiB 检查。 |
| **3** | `Lab.Android` | **OpenCV `4.11.0` → `4.12.0` 独立升级**：修复 OpenCV 4.11 自带 `libc++_shared.so` 的 4 KiB 对齐问题。 | PC 4.11 fixtures 回归对照通过；明确记录引擎依赖升级及“真机画质/性能待验收”。 |
| **4** | `Lab.Android` | **正式引擎契约、输出网格强制对齐与 Lab App 接入**：实现 `AndroidRestorationEngine`、120s 空闲释放、元数据、`OutputGrid.restoreToInput` 强制输入尺寸返回、`@ExperimentalRestorationApi` 隔离；Lab `:app` 改走 `restore()` 并更新诊断导出与 `README.md`。 | 1× / 1.5× / 2× / 2.5× 输出尺寸恒等于输入尺寸契约测试、自动回退/严格模式测试、取消与空闲释放测试全部通过。 |
| **5** | `KitsuneScan` & `Lab.Android` | **交付契约文档对齐**（PR #13 合并后）：主仓更新 `ARCHITECTURE.md` / `TEST_PLAN.md` 的跨仓交付条款为 submodule 钉 tag；Lab 仓新增精简版 `docs/ENGINE_DELIVERY.md` 与 `docs/QNN_LICENSE_REVIEW.md`。 | 文档条款前向一致，无遗留 Maven 发布假设。 |
| **6** | `KitsuneScan` | **阶段 03 子模块挂载与适配层接入**（待首个验收 tag `engine-v1.0.0` 就绪后合入 `main`）：挂载 `external/engine`、接入 `:engine`（`standard`）、实现 `LocalRestorationAdapter`、改造 `RestorationCoordinator` 生命周期、补充 CI tag 门禁与 APK 16 KiB / ABI / R8 验证。 | 更新 `IMPLEMENTATION_PROGRESS.md`，附完整 CI 结果与真实设备验收报告。 |

> [!WARNING]
> **合规红线重申**：在 STRnet2/STRAIDR 权重与 QNN Runtime 再分发许可未获明确确认前，公开仓库、子模块构建配置、APK 与 Release 严禁内置模型权重或公开发布 QNN 运行时；模型包继续由用户本地手动导入。

---

## 5. 下一步启动前的待确认事项

1. **方案审阅**：上述整理稿是否准确完整覆盖你的预期？
2. **Lab PR #4 处置授权**：是否授权在开始步骤 1 时关闭 `KitsuneScan.Lab.Android` 的 Draft PR #4（保留 `refactor/lib-android-delivery` 分支）？
3. **主仓 PR #13 协调方式**：倾向于先审阅合并现有 PR #13 再按步骤 5 提增量文档修订 PR，还是直接在 PR #13 分支上把 Maven 交付条款改为 submodule 方案？
4. **开发环境权限准备**：当前云端工作区仅挂载了 `sirarikako/KitsuneScan`；正式启动步骤 1～4（修改 `Lab.Android` 并推送分支/提交 PR）前，需将 `sirarikako/KitsuneScan.Lab.Android` 一并挂载到当前项目资源中。
