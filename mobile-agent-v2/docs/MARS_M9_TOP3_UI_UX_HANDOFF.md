# Mars M9 重点功能 UI/UX 改造交接规格书（给 Codex 执行）

> **工作区与适用基线**：`/home/user/mars-wt/mars-3.1-horizon-orbit`（分支 `feat/mars-3.1-horizon-orbit`）  
> **前置已完成状态**：三项重点功能的全部 **纯 Kotlin 核心能力、安全策略、工具注册、协议编排与单元测试** 已在本分支落地并验通。本文档专供 Codex 承接 **Android 原生 View / XML / 交互接线（UI/UX 层）**，零臆测、按图施工。

---

## 0. 给 Codex 的硬性红线（开始写代码前必读）

1. **禁止触碰冻结路径**（`AGENTS.md §2`）：
   - `mobile-agent-v2/core-kernel/`、`mobile-agent-v2/core-spi/`
   - 任意 `AndroidManifest.xml` 与 `build.gradle.kts`（保持 `usesCleartextTraffic="false"`、`versionCode` 不变）
   - `Gate2RejectionClassifier.kt`、`Mode1TaskOrchestrator.kt`、`skill/GuiCapabilityDriver.kt`、`skill/GuiSkillRiskGate.kt`、`voice/VoiceSessionOrchestrator.kt`、`voice/VoiceSessionForegroundService.kt`
2. **严格遵守视觉与动效铁律**（先读 `mobile-agent-v2/docs/MARS_UI_VISUAL_AND_MOTION_SPEC.md` §1、§6 与 `MarsThemeTokens.kt`）：
   - **零纯黑 / 零纯白**：禁止 `#000000`、`#FFFFFF`、`Color.BLACK`、`Color.WHITE`，统一使用 `MarsPalette` 语义槽位（底色 `bgCanvas / bgSurface / bgSurfaceAlt`，正文字 `textPrimary / textSecondary`，小字语义用 `ink*`，图标/色条用 `accent*`）。
   - **对比度与反 AI 塑料味**：所有文字 `>= 4.5:1`（`MarsSettingsAndContrastContractTest` 有严格门禁）；同卡最多 2 层容器嵌套；严禁将 `MARS_ATMOSPHERE_GRADIENT` 用于卡片、普通按钮或弹窗背景；新卡片/浮层必须接入 `MarsMatteSurfacePolicy.resolve(palette, reducedMotion, elderCare)`。
   - **热区与字体排版**：所有可点击控件热区 `>= 48dp × 48dp`（小胶囊通过外层容器或 `TouchDelegate` 补足）；所有时长、步数、金额、百分比、SHA 摘要启用 `fontFeatureSettings = "tnum"`。
   - **动效降级**：检测 `Settings.Global.ANIMATOR_DURATION_SCALE == 0f`，开启减弱动效时零帧直达终态，禁止无休止脉冲重绘。
   - **图标风格不混用**：同一视觉容器内严禁混用实心 `ic_mars_*.xml` 与线性 Lucide `VectorDrawable`。
   - **5 态完备**：每个新增/改版组件显式覆盖「正常态 / 空态 / 加载运行态 / 报错拦截态 / 极端数据态（`1.3x` 大字、`360dp` 窄屏、关怀模式）」。
3. **架构铁律**（`ARCHITECTURE.md §5`）：
   - **Single Writer**：UI 只消费不可变快照/UiModel，不在 `MainActivity` 或面板 View 复制平行布尔状态；
   - **私有匿名 `*Host` 注入**：不向 `MainActivity` 增加 `public` 业务回调，后台切主线程 `handler.post` 必检 `!host.isDestroyed()`；
   - **脱敏铁律**：UI 与日志中绝对禁止出现明文 `apiKey`、`shared_key`、`Authorization` 或物理 `baseUrl` 主机名。

---

## 1. 已就绪的后端接口清单（Codex 直接绑定，勿重复造轮子）

| 模块归属 | 已落地 Kotlin 文件与关键 API | 核心返回值 / 字段 |
| :--- | :--- | :--- |
| **Track A：主对话扩展工具 + 种子变体** | `variant/MarsVariantContract.kt` (`VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE` / `TOOL_READ_WORKSPACE_DOCUMENT` / `TOOL_LIST_GUI_PLAYBOOKS`)<br>`chat/tool/CoreChatTools.kt`<br>`variant/MarsSeedVariants.kt` (`OFFICE_ASSISTANT` / `DEEP_RESEARCHER`) | `TaskRuntime.chatToolRegistry` 已接入知识库/工作区只读文件/示教列表；新增「办公助理」「深度研报」两个只读种子变体 |
| **Track A：附件 Swarm + 实时角色进度** | `swarm/MarsSwarmContract.kt` (`SwarmLiveRoleStatus`, `SwarmLiveRoleState`, `SwarmLiveProgress`)<br>`swarm/MarsSwarmOrchestrator.kt` (`attachmentSummary`, `onProgress`)<br>`voice/CascadeTextConversation.kt` (`ChatAttachment.Text` 放行 Swarm + `onSwarmProgress`)<br>`ui/widget/MarsSwarmTraceUiModel.kt` (`MarsSwarmTraceUiFormatter.formatLiveProgress`) | 运行中持续回调 `SwarmLiveProgress`；通过 `MarsSwarmTraceUiFormatter.formatLiveProgress(progress)` 直接产出 `SwarmTraceCardUiState` |
| **Track B：示教浮窗去盲录 + 一键撤步** | `teaching/GuiTeachingRecorder.kt` (`undoLastStep()`, `recentStepSummaries()`)<br>`teaching/GuiTeachingOverlayState.kt` (`GuiTeachingOverlayPolicy.snapshot(recorder)`) | 返回不可变 `GuiTeachingOverlaySnapshot`（`pillLabel = "● 示教 · N 步"`, `canUndo`, `canFinish`, `recentSteps`, `blockMessage`） |
| **Track B：读屏二跳推荐 + 长屏拼接** | `screen/ScreenAnalysisFollowUpPolicy.kt` (`recommend(completed, elderCare)`)<br>`screen/MultiScreenStitcher.kt` (`stitch(captures)`) | 返回最多 3 个脱敏 `ScreenFollowUpAction`；`MultiScreenStitcher.stitch` 支持最多 4 屏同包名去重拼接 + Gate 1 过滤 |
| **Track C：关怀一键页面防诈体检** | `ElderPageSafetyAdvisor.kt` (`assessSurface`, `assessRepresentation`, `assessLabels`, `ElderSafetyLevel`, `ElderPageSafetyVerdict`) | 返回 `level`（`HIGH_RISK_STOP` / `CAUTION_VERIFY` / `NO_OBVIOUS_TRAP`）、`headlineZh`、`plainExplanationZh`、`safeStepZh`、`spokenScriptZh`、`suggestCallFamily` |
| **Track C：远端快捷指令 + 产物预览** | `terminal/RemoteWorkstationQuickOps.kt` (`availableTemplates`, `buildValidatedPlan`)<br>`terminal/RemoteArtifactPreviewPolicy.kt` (`format`, `formatDeliveryEntry`, `RemoteArtifactPreviewModel`) | 快捷模板经 `RemoteAuditedCommandPlanner` 审计后进确认卡；产物自动识别 Markdown / Diff / 安全 SVG / 文本并脱敏限长 |

---

## 2. 分模块 UI/UX 改造施工蓝图

### Track A：Swarm 实时进度卡片 + 新种子变体展示 + `/swarm` 快捷触发

#### A1. `MarsSwarmTraceCardView.kt`：接入运行中流式进度与附件标识
- **改造点**：
  1. 在时间线运行中气泡/卡片增加 `bindLiveProgress(progress: SwarmLiveProgress)` 方法（复用 `MarsSwarmTraceUiFormatter.formatLiveProgress(progress)` 产出的 `SwarmTraceCardUiState`），完成后无缝原地过渡到现有的 `bind(summary: SwarmRunSummary)`（**禁止重建整卡 View，防止闪烁和滚动跳动**）。
  2. **运行态细节**：
     - 头部副标题显示 `多角色协作中（含附件） · 1/3 完成 · 2.1s`（时间用 `tnum`），弱对比度边界仅用 `1dp borderSubtle` + 左侧 `3dp` `accentPrimary` 色条（`ANIMATOR_DURATION_SCALE > 0f` 时可随 `RUNNING` 状态柔和呼吸，降级为 `0f` 时静止）。
     - 展开后沿用 Wave 2 落地的**两行窄屏角色行**：
       - **第 1 行**：角色名（`textPrimary`, `14sp Medium`） + 右侧实时状态胶囊（`排队中 NEUTRAL` / `执行中 ACCENT` / `已完成 SUCCESS` / `已失败 DANGER`） + 耗时（`tnum`, `--` 或 `1.6s`）。
       - **第 2 行**：`tierLabel · 推理: 低/中/高 · @workerAlias`（`textSecondary`, `12sp`）。
  3. **5 态校验**：
     - 加载态：`0/3 完成`、角色初始全部为 `排队中`，耗时 `--`；
     - 部分失败/降级：`degradedNotice` 走 `accentWarning` + `inkWarning`；
     - 窄屏 `360dp` + `1.3x` 字体：第 1 行角色名 `ellipsize="end"` + 第 2 行自动换行不裁剪。

#### A2. 顶栏与变体面板对新种子变体的展示
- **改造点**：
  - `MarsVariantBadgeView` / `MarsVariantControlSheetView` 已从 `MarsSeedVariants.ALL` 渲染清单；请核查两件事：
    1. 「办公助理」「深度研报」两个新变体在 `MarsVariantControlSheetView` 的工具权限说明区能清晰显示**「知识库检索 / 工作区只读 / 比价 / 读屏」中文标签**（不要把英文 snake_case 工具名 `search_knowledge_base` 直接裸露给用户）。
    2. 在 `MarsDualModeComposerView`（`QuickSlashAction`）中增加 `/swarm ` 快捷指令项（标题 `多角色协同 (/swarm)`，副标题 `并行拆解与交叉审校（支持文本附件）`），**关怀模式下显式置灰锁定（`elderCare == true` 时不可点）**，与 `/sh`、`/build` 锁定交互保持一致。

---

### Track B：跨应用悬浮示教 HUD + 读屏二跳推荐芯片 + 长屏拼接开关

#### B1. `Mode1TaskOverlay.kt` & `MarsEdgePanelOverlayView.kt`：消灭示教“盲录”
- **数据绑定**：由 `GuiTeachingRecorder` 状态变化触发，调用 `GuiTeachingOverlayPolicy.snapshot(recorder)` 获取 `GuiTeachingOverlaySnapshot`。
- **视觉布局规格**：
  1. **顶部自适应胶囊（`Mode1TaskOverlay`）**：
     - 当 `snapshot.active == true` 时，强制走 Tier 2（状态栏下方居中安全区）胶囊，显示 `snapshot.pillLabel`（如 `● 示教 · 3 步`），数字使用 `tnum`，圆点着色 `palette.accentPrimary`，点击展开/收起浮窗操作舱。
  2. **侧边操作舱（`MarsEdgePanelOverlayView`）**（保持现有左右镜像与 `EdgePanelModel` 物理定位不变）：
     - 顶部紧凑标题条：目标包名 + `steps / maxSteps`（`tnum`）+ 最近 1–2 条 `snapshot.recentSteps` 摘要（单行 `ellipsize="end"`）。
     - 3 个 `>= 48dp` 触控按钮（`minHeight = 48dp`）：
       - **撤销上一步**（`enabled = snapshot.canUndo`，置灰时 `alpha = 0.4f`）：调用 `recorder.undoLastStep()` 并立即刷新 `snapshot` + `MarsFeedbackCue.MICRO_DETENT`；
       - **结束并保存**（`enabled = snapshot.canFinish`，主操作态 `primaryActionFill`）：调用 `recorder.finish()` 后拉回主界面审校保存，或触发现有保存回调；
       - **取消示教**（描边/危险次操作）：调用 `recorder.abort()`。
     - 当 `snapshot.blockMessage != null` 时（如误入密码/支付页拦截），以 `inkDanger` 高亮展示阻断原因并自动收敛回 `IDLE`。

#### B2. `MarsScreenAnalysisResultOverlay.kt`：读屏结果“二跳动作芯片” + 长屏拼接入口
- **数据绑定**：收到 `EdgeScreenAnalysisCompleted` 后，调用 `ScreenAnalysisFollowUpPolicy.recommend(completed, elderCare)` 拿到最多 3 个 `ScreenFollowUpAction`。
- **视觉布局规格**：
  1. **二跳动作横条**：放在结果正文下方、关闭按钮上方，采用横向 `Flexbox` / `HorizontalScrollView` 胶囊行，每个芯片包在 **`minHeight = 48dp`** 的可点热区内（视觉胶囊高度 `34dp` 居中，不违规）。
     - `action.primary == true` 使用柔和强调描边（`accentPrimary` 30% + `inkPrimary`），其余用 `bgSurfaceAlt` + `textPrimary`。
     - 点击路由映射：
       - `COMPARE_PRICES` / `HANDOFF_TO_CHAT` → 带着 `action.promptOrPayload` 填入主对话并触发提交；
       - `SAVE_LANGUAGE_NOTE` → 调用 `LanguageNoteStore` 或带入法语私教对话；
       - `READ_ALOUD` → 触发本机语音朗读（如 `ChatReadAloud`）；
       - `ADD_CALENDAR_REMINDER` / `SAVE_TO_KNOWLEDGE_BASE` → 走现有 `OfficeToolsUiController` / `KnowledgeBaseStore` 入库并 Toast 反馈；
       - `COPY_SUMMARY` → 复制到剪贴板并 Toast。
  2. **长屏滚动拼接开关**（针对公众号长文、长聊天、长商品详情页）：
     - 在边缘分析面板预设栏旁增加紧凑勾选开关「拼多屏（最多 4 屏）」(`minHeight = 48dp`)。
     - 开启后由无障碍侧按安全间隔执行 2–4 次上滑采集 `ScreenRepresentation`（切应用自动中止），交给 `MultiScreenStitcher.stitch(captures)` 合并去重后提交 `ScreenAnalysisCloudClient`，结果卡顶部展示元数据脚注 `已拼接 N 屏 · 去重 M 行`（`tnum`）。

---

### Track C：关怀模式一键反诈防误扣卡 + 远端电脑快捷操作与产物预览

#### C1. `ElderCareHomeView.kt`：打通「看这页靠不靠谱」一键体检结果卡
- **入口触发**：点击现有 `ElderCareHomeView` 的**「看这页靠不靠谱」**大磁贴（或在跨应用浮窗长辈态下点唯一主分析按钮）。
- **交互流（极简零门槛，仅 1 步）**：
  1. 采集当前目标前台窗口（复用 `ScreenRiskInspector` 的受保护窗口守卫，绝不强读银行/密码页）；
  2. 调用 `ElderPageSafetyAdvisor.assessSurface(...)` / `assessRepresentation(...)` 得出 `ElderPageSafetyVerdict`；
  3. **自动大白话语音播报** `verdict.spokenScriptZh`（遵守 `MarsFeedbackCueResolver` 收音防串音规则），同时弹出居中大字结果卡。
- **视觉布局规格（关怀模式专属约束）**：
  - 全卡字号上调：标题 `20sp Bold`，正文解释 `17sp Regular`，行高 `1.45`；严格遵守 `ElderCareHomeView` 单列或大块间距，禁止小号图标或英文技术标签。
  - **严格遵循 `DEGRADED_HIGH_CONTRAST`**（`MarsMatteSurfacePolicy`：`elderCare = true`）：零渐变、零多余阴影、高对比实底边框。
  - 3 档状态色映射：
    - `HIGH_RISK_STOP`：`dangerFill` 左侧粗条 + `inkDanger` 标题 + `HARD_STOP` 警示振动；
    - `CAUTION_VERIFY`：`accentWarning` 左侧粗条 + `inkWarning` 标题；
    - `NO_OBVIOUS_TRAP`：`borderSubtle` + `textPrimary`（**严禁使用诱导性满绿“绝对安全”文案，忠实呈现 `verdict.headlineZh`**）。
  - 底部固定最多 **2 个超大按钮**（`minHeight = 56dp`）：
    - 主按钮：**「再听一遍」**（重播 `spokenScriptZh`）；
    - 次按钮（当 `verdict.suggestCallFamily == true` 时升为醒目主操作）：**「给家人打电话 / 问问 Mars」**。

#### C2. 远端工作站快捷指令条 + `RemoteArtifactPreviewSheet` 产物预览弹窗
- **C2.1 快捷指令条（Composer 蓝暮远端态 / 远端面板顶部）**：
  - 调用 `RemoteWorkstationQuickOps.availableTemplates(nodeReady, elderCare)`：仅在 `nodeReady && !elderCare` 时显示水平滚动胶囊栏（`minHeight = 48dp` 热区，`accentSecondary` 火星蓝暮细描边）。
  - **安全铁律**：点击任何快捷胶囊后调用 `RemoteWorkstationQuickOps.buildValidatedPlan(template.id, workspace)`，将返回的 `PlannedRemoteCommand` **写入现有 `RemoteCommandConfirmationCard` 预览确认卡片**（显示完整 `argv` 与只读说明），**绝不跳过确认直接执行**。
- **C2.2 产物预览弹窗（绑定完成态 `WorkstationDeliveryCard` 文件行 / 产物卡片）**：
  - 每个可预览文件行右侧增加 `minHeight = 48dp` 触控入口（`预览`）；点击后使用 `RemoteArtifactPreviewPolicy.format(...)` / `formatDeliveryEntry(...)` 构造 `RemoteArtifactPreviewModel`。
  - BottomSheet（挂在 `MainDialogHost` 或同级 themed sheet 下）内部布局（遵循 <= 2 层嵌套）：
    - 顶部元数据条：`model.displayPath` + `model.kind.labelZh` 语义徽标 + `model.sizeLabel · sha256: model.shortSha256`（`tnum`）。
    - 若 `model.redacted == true` 或 `model.blockedReason != null`：展示琥珀色安全提示条（`inkWarning`）。
    - 主体渲染按 `model.kind` 分发：
      - `MARKDOWN` → 复用已有 `MarsMarkdownRenderer`；
      - `DIFF` → 等宽字体显示，`+` 行叠浅绿底、`-` 行叠浅红底（对比度均保持 `>= 4.5:1`，禁止硬编码高亮）；
      - `SVG_GRAPHIC` → **仅当 `blockedReason == null`** 时复用现有 `MarsGraphicCodeBlockView` / `MarsOffscreenGraphicRenderer`；
      - `TEXT_LOG` → 等宽可滚动文本区（显示 `model.truncated` 截断提示）；
      - `METADATA_ONLY` → 居中空/降级说明，不渲染正文。
    - 仅暴露 1 个底部关闭按钮（`minHeight = 48dp`）及可选“复制安全片段”按钮（同样经 `VariantSecretGuard.redact` 校验）。

---

## 3. Codex 交付前验收清单与命令门禁

Codex 完成上述 UI/UX 接线与对应单元测试后，**必须**按序跑通以下全部离线命令并确认无红线越界：

```bash
# 1. 确认零冻结文件被改动
git diff --name-only HEAD -- \
  mobile-agent-v2/core-kernel/ \
  mobile-agent-v2/core-spi/ \
  '**/AndroidManifest.xml' \
  '**/build.gradle.kts' \
  mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/Gate2RejectionClassifier.kt \
  mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/Mode1TaskOrchestrator.kt \
  mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/skill/GuiCapabilityDriver.kt \
  mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/skill/GuiSkillRiskGate.kt \
  mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/voice/VoiceSessionOrchestrator.kt \
  mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/voice/VoiceSessionForegroundService.kt

# 2. 跑通对比度、护眼、波次契约及全量 JVM 单元测试
cd /home/user/mars-wt/mars-3.1-horizon-orbit/mobile-agent-v2
ANDROID_HOME=/home/user/Android/Sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./gradlew \
  :app:testStandardDebugUnitTest :core-kernel:test :core-spi:test \
  --offline --no-daemon --max-workers=2 \
  -Dorg.gradle.jvmargs=-Xmx3g -Dkotlin.daemon.jvmargs=-Xmx3g

# 3. 离线打包验证资源 XML 与 R 类编译无误
ANDROID_HOME=/home/user/Android/Sdk JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./gradlew \
  :app:assembleStandardDebug \
  --offline --no-daemon --max-workers=2 \
  -Dorg.gradle.jvmargs=-Xmx3g -Dkotlin.daemon.jvmargs=-Xmx3g
```

> 验收标准：`0` 失败、`0` 跳过、`MarsSettingsAndContrastContractTest` / `MarsMatteUiRevampTest` / `MarsSwarmTraceUiModelTest` / `ElderCareAndDialectTest` 全绿，且日夜截图无 `#000000` / `#FFFFFF` 与热区截断。
