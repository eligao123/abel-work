# Mars Mobile Agent v2 — 视觉深化、微交互动效与触觉声学工程规范

> **适用硬件与架构边界**：Samsung Galaxy S24 (`SM-S9210`, 6.2" 1080×2340 120Hz LTPO OLED, X 轴线性马达, Android 14+/API 31+, 无 Root / 无 ADB) · 纯原生 Android View + 纯 Kotlin 无依赖状态机（零 Jetpack Compose、零第三方重型 UI 库、纯 JVM 离线可测）。

---

## 1. 护眼双主题色彩系统与 WCAG AA 对比度核算（`MarsThemeTokens`）

### 1.1 防拖影与防眩光铁律

- **零纯黑 / 零纯白**。`EYE_CARE_DARK`、`EYE_CARE_DARK_WARM` 与 `EYE_CARE_LIGHT` 的色板槽位避开 `#000000` 与 `#FFFFFF`，以减少 OLED 暗部拖影和高亮眩光。
- **暖色表面与双轨语义色**。深色以暖炭黑 `#12100F` 为画布，浅色以暖纸米 `#FAF6F0` 为画布。火星陶土 `accentPrimary` 用于主强调，冷雾蓝 `accentSecondary` 用于辅助强调。图标、色条和声波使用 `accent*`，小字使用 `ink*`。浅色主题下，`accentPrimary`、`accentSuccess` 与 `accentDanger` 在 `bgSurface` 上均低于小字要求的 `4.5:1`。
- **对比度口径**。按 `MarsColorMath` 的 WCAG 2.1 sRGB 相对亮度逻辑计算，保留两位小数。表中数字按深色、浅色顺序排列，默认以同主题的 `bgSurface` 为背景。急停一行以 `dangerFill` 为背景。小字采用 `4.5:1` 门槛，传达信息的非文本图形采用 `3.0:1` 门槛。

| 语义槽位 | 暖炭黑深色 (`values-night`) | 暖纸米浅色 (`values`) | 对比度计算值（深色 / 浅色） | 用途边界 |
| :--- | :--- | :--- | :--- | :--- |
| `bgCanvas` | `#12100F` | `#FAF6F0` | — | 全局画布、顶栏、底栏衬底 |
| `bgSurface` | `#1E1A18` | `#F1EAE0` | — | 时间线卡片、AI 气泡、抽屉 |
| `bgSurfaceAlt` | `#28221F` | `#E7DDD0` | — | 核价表斑马行、状态胶囊、热补充胶囊底 |
| `bgUserBubble` | `#28221F` | `#E7DDD0` | — | 用户文本与语音转写气泡 |
| `surfaceInput` | `#1A1614` | `#F5EFE6` | — | 输入框与可编辑控件底色 |
| `surfaceElevated` | `#241F1C` | `#F7F2EA` | — | 抬升卡片与对话框底色 |
| `primaryActionFill` | `#2D2622` | `#E5D9CA` | — | 主操作按钮底色 |
| `borderSubtle` | `#3D3530` | `#D4C7B7` | `1.44:1` / `1.39:1` | `1dp` 细描边、表格与抽屉分隔线 |
| `textPrimary` | `#EFEAE4`（暖夜 `#DDD6C7`） | `#1F1A17` | `14.44:1`（暖夜 `11.94:1`） / `14.43:1` | 正文、标题、核价等宽金额 |
| `textSecondary` | `#C4BAB0` | `#4A413A` | `9.04:1` / `8.34:1` | 时间戳、步骤副标题、来源脚注 |
| `textHint` | `#A89E94` | `#5E544C` | `6.56:1` / `6.17:1` | 输入提示与辅助文案 |
| `accentPrimary` / `inkPrimary` | `#D88A72` / `#E09A84` | `#A8553E` / `#8E422E` | 图形 `6.41:1` / `4.36:1`，文本 `7.50:1` / `5.92:1` | 火星陶土，语音声波与运行中卡片色条 |
| `accentSecondary` / `inkSecondary` | `#8BA8C7` / `#9EB8D4` | `#35699E` / `#2B5784` | 图形 `7.01:1` / `4.80:1`，文本 `8.44:1` / `6.28:1` | 冷雾蓝，用于辅助强调 |
| `accentSuccess` / `inkSuccess` | `#7CC494` / `#8CD0A3` | `#2E7D4F` / `#236640` | 图形 `8.37:1` / `4.22:1`，文本 `9.59:1` / `5.77:1` | 任务完成、侧边栏正常呼吸、最低到手价徽标 |
| `accentWarning` / `inkWarning` | `#E2B085` / `#E8BC94` | `#8C5E22` / `#744D18` | 图形 `8.87:1` / `4.70:1`，文本 `9.91:1` / `6.24:1` | 人工接手、L2 生物识别、Gate 1 污染源提示 |
| `accentDanger` / `inkDanger` | `#FF6B6B` / `#FF8A8A` | `#D32F2F` / `#A41E1E` | 图形 `6.22:1` / `4.17:1`，文本 `7.61:1` / `6.32:1` | 急停与 Gate 1 阻断标记 |
| `dangerFill` + `onFill` | `#FF6B6B` + `#12100F` | `#D32F2F` + `#FAF6F0` | `6.84:1` / `4.62:1` | 顶栏与侧边栏实心「🛑 急停」胶囊及文字 |
| `scrim` | `#A60D0B0A` | `#661F1A17` | — | 抽屉或侧边栏展开时的半透明遮罩（ARGB） |

`MARS_ATMOSPHERE_GRADIENT` 在 Kotlin 两套色板中共用 `#DF8A70`、`#E2B085`、`#9E8292`，使用范围见第 6.1 节。

---

## 2. 三层空间拓扑与组件规格

```mermaid
flowchart TD
    Top["顶栏 MarsTopBarView (48dp)\n[≡ 抽屉 48×48] · [状态胶囊 28dp] · [🛑 急停胶囊 64×32 @ 48dp热区]"]
    Mid["中部统一对话时间线 (RecyclerView / ScrollView, 12dp 页边距, 10dp 卡间距)\n气泡(84%宽, 16dp/4dp收角) · TASK_CARD · L2_APPROVAL_CARD · PRICE_TABLE_CARD · STEERING_NOTE_CHIP · SOUL_DIFF_CARD"]
    Bot["底部双模态切换舱 MarsDualModeComposerView (56dp)\nTYPING ↔ VOICE_CONNECTING ↔ VOICE_LIVE ↔ VOICE_LIVE_KEYPAD"]
    Edge["全局浮层 MarsEdgePanelOverlayView\n静默吸附(4×56dp) ↔ 执行呼吸(8×64dp) ↔ 自由拖拽(10×64dp) ↔ 镜像四联胶囊"]

    Top --> Mid --> Bot
    Edge -. "WindowManager / Root Overlay" .-> Mid
```

### 2.1 卡片与徽标渲染细节（`MarsCardDrawable` & `MarsDrawables`）
- **统一护眼底色 + `3dp` 裁切左侧状态轨**：所有内联卡片统一使用 `bgSurface` + `1dp borderSubtle` + `14dp` 圆角，`3dp` 状态色条通过 `Canvas.clipPath(roundRectPath)` 贴合圆角内壁绘制，并支持 `ViewLayoutDirection` RTL 自动镜像，绝不出现直角溢出或刺眼满底色块。
- **低眩光语义徽标**：采用 `accent` 叠加 `alpha = 36 (~14%)` 合成在 `bgSurface` 上的柔和底色 + `50% alpha` 细描边 + `ink` 文本色。
- **核价对比表（`MarsPriceTableCardView` + `PriceTableFormatter`）**：
  - 金额统一以整数「分（`Long`）」计算，避免浮点误差；格式化为固定两位小数 `¥3,988.00` 并开启 OpenType `fontFeatureSettings = "tnum"`（等宽数字对齐小数点）。
  - 隔行斑马底色 `bgSurfaceAlt`，单行最低到手价自动挂载鼠尾草绿徽标，尾部展示来源总数及 Gate 1 污染拦截数（`gate1BlockedSources > 0` 时自动切琥珀警示墨色）。

---

## 3. 微交互与 120Hz 动效参数规格（`MarsMotion` & `MarsEasing`）

所有动效均检测系统无障碍开关 `Settings.Global.ANIMATOR_DURATION_SCALE == 0f`；开启「移除动画」时自动跳过过渡插值、零帧直达终态，呼吸曲线固定输出 `alpha = 1.0f`。

### 3.1 曲线控制点定义
| 曲线令牌 | Cubic Bezier `(x1, y1, x2, y2)` | 物理体感与适用场景 |
| :--- | :--- | :--- |
| `EMPHASIZED_DECELERATE` | `(0.05, 0.70, 0.10, 1.00)` | One UI 标志性快起柔停：时间线卡片入场、人工接手面板展开、侧边栏 `160ms` 展开 |
| `STANDARD` | `(0.20, 0.00, 0.00, 1.00)` | 底部输入框 ↔ 实时语音条 `240ms` 原地变形 |
| `ACCELERATE_EXIT` | `(0.30, 0.00, 0.80, 0.15)` | 侧边栏 `120ms` 收起退出 |
| `DAMPED_SNAP` | `(0.22, 1.12, 0.36, 1.00)` | 侧边栏松手 `180ms` 磁吸贴边（中段约 `2%` 阻尼微回弹，落点精确归 `1.0`） |

### 3.2 底部双模态切换舱原地变形（`MarsDualModeComposerView`）
1. **触发路径（`ComposerMorphMachine`）**：
   - `TYPING` 态草稿为空时，右侧按钮显示天青蓝 `🎙`；点击瞬间发出 `MarsFeedbackCue.MIC_OPEN`（双脉冲轻弹 + `C5→G5`），状态跃迁至 `VOICE_CONNECTING` 并启动会话。
   - 容器执行 `240ms` `STANDARD` 曲线缩放过渡（`scaleX: 0.97 -> 1.00`，边框渐变为 `accentPrimary`），内部语音控制行以 `120ms` 快速淡入（`alpha: 0 -> 1`），上方对话时间线零位移、保持滚动与卡片实时刷新。
2. **实时声波动效（`MarsVoiceWaveformView` + `WaveformEnvelope`）**：
   - 21 根 `3dp` 圆头竖条（间距 `3dp`），采用时间步长指数包络（起音 `attack = 28ms`，释音 `release = 160ms`，中心抛物线衰减 `1 - 0.55 * d^2`），60Hz 与 120Hz 刷新率下视觉速度完全一致。
   - 静音或挂断后包络自然衰减至 `< 0.004` 即停止 `postInvalidateOnAnimation()`，**空闲态零重绘开销**。
3. **通话中混合打字（`VOICE_LIVE_KEYPAD`）**：
   - 通话中点按 `⌨` 按钮，保持顶部语音条与麦克风收音不断连，下方展开内联输入框，发送文本标记 `duringLiveCall = true` 作为运行中热补充（`STEERING_NOTE_CHIP`）。
4. **全局急停瞬时复位**：收到 `ComposerEvent.EmergencyStop` 时以 `animate = false` 零延迟切回 `TYPING` 并断开语音通道。

### 3.3 One UI 自由拖拽侧边栏 + 磁吸贴边 + 左右镜像（`MarsEdgePanelOverlayView`）
1. **窄热区防系统返回手势冲突**：
   - 触控盒固定为 `24dp × 72dp`（空闲视觉条 `4dp × 56dp, alpha = 0.45`，呼吸态 `8dp × 64dp`，拖拽态 `10dp × 64dp`），仅占侧边局部纵段，绝不全高拦截 Android 系统侧滑返回手势。
2. **手势三态消歧（`EdgeGestureTracker`）**：
   - 位移 `<= 8dp` 抬手 → `Tap`（展开/收起胶囊）；
   - 朝屏幕内侧水平主导滑动（`|dx| >= 1.5 * |dy|`）且内滑距离 `>= 18dp` → `InwardSwipe`（立即触发 `160ms` 展开 + `10ms` 微振）；
   - 纵向移动 `> 8dp` 或按住满 `400ms` → `DragStarted`（放大至 `10dp × 64dp` 全屏跟手拖动，自动夹紧避开顶部挖孔状态栏与底部手势横条 `safeTopPx / safeBottomPx + 16dp`）。
3. **速度投影磁吸计算（`EdgeSnapGeometry.snap`）**：
   - 松手时采集 `VelocityTracker` 水平速度 $v_x$，按 `0.12s` 窗口计算投影中心 $x_{\text{proj}} = x_{\text{center}} + 0.12 \cdot v_x$：`< screenWidth / 2` 吸左边缘，否则吸右边缘；以 `180ms` `DAMPED_SNAP` 动画落位，持久化 `EdgeDock(side, yFraction)` 并触发 `MICRO_DETENT`（`10ms` 静默微振）。
4. **左右镜像自适应与 Fail-Closed 隐身守卫**：
   - 吸附右边缘时：`pivotX = capsuleWidth`，按钮右对齐，向屏幕左侧展开；
   - 吸附左边缘时：`pivotX = 0f`，按钮左对齐，自动镜像向屏幕右侧展开；
   - `3000ms` 无交互自动平滑缩回（胶囊内任意触摸自动顺延 `3000ms`）；
   - **安全铁律**：仅当 `hardwareKeyBindingActive == true`（已绑定物理取消/急停键）时才允许 `hideWhenIdle` 在空闲态隐藏手柄，杜绝出现「既无可见侧边栏、又无物理快捷键」的失控盲区。

---

## 4. 视听触三位一体：Galaxy S24 X 轴线性马达与防串音矩阵（`MarsFeedbackCue`）

| 枚举令牌 | 对应场景 | `VibrationEffect` 波形 `(timingsMs / amplitudes)` | 合成音调 (`EarconToneSpec`) | 收音窗口行为 |
| :--- | :--- | :--- | :--- | :--- |
| `MIC_OPEN` | 点击切换实时通话 / 开麦 | `[0, 12, 40, 22]` / `[0, 110, 0, 200]` | `C5(523Hz,40ms) → 10ms → G5(784Hz,40ms)` (`90ms`) | 进收音前播放或静音 |
| `MIC_CLOSE` | 挂断实时通话 / 闭麦 | `[0, 22, 40, 12]` / `[0, 170, 0, 100]` | `G5(40ms) → 10ms → C5(40ms)` (`90ms`) | 闭麦后播放 |
| `ACK_TICK` | 快脑接单 / 热补充插针 | `[0, 15]` / `[0, 150]` | `G6(1568Hz, 18ms)` 极轻单音嗒声 | **强制静音，仅保留振动** |
| `MICRO_DETENT` | 侧边栏磁吸卡位 / 主题切换 | `[0, 10]` / `[0, 90]` | `null`（纯触觉静默） | 纯触觉静默 |
| `SILENT_SELF_HEAL` | 滚动广告微抖动自愈跳过 | `null`（零振动） | `null`（零声音，仅卡片角落微闪） | 零振动零声音 |
| `ATTENTION_HANDOFF` | 人工接手 / L2 生物识别 | `[0, 35, 80, 35, 80, 55]` / `[0, 120, 0, 170, 0, 230]` | `E5(659Hz,80ms) → 30ms → C5(523Hz,110ms)` | **强制静音，仅保留三连渐强振动** |
| `TASK_COMPLETE` | 任务完成 / 核价对比出表 | `[0, 18, 60, 40]` / `[0, 100, 0, 190]` | `C5(50ms) → E5(50ms) → G5(60ms)` (`160ms`) | **强制静音，仅保留收尾振动** |
| `HARD_STOP` | Gate 1 拦截 / 物理或按键急停 | `[0, 90, 50, 90]` / `[0, 255, 0, 255]` (`USAGE_ALARM`) | `A3(220Hz,110ms) → 30ms → F3(175Hz,140ms)` | **强制静音，保留重锤双振** |

- **防串音铁律（`MarsFeedbackCueResolver` + `AndroidMarsFeedbackEngine.emitCue`）**：当 `micWindow` 处于 `LISTENING` 或 `DUPLEX_ACTIVE`（或 `voiceAudioActiveProvider()` 返回 `true` / 异常 Fail-Closed）时，所有 `earconSpec` 强制裁剪为 `null`（`SUPPRESSED_MIC_CAPTURING`），且在开麦瞬间可通过 `silenceForVoice()` 立即静音正在播放的 `AudioTrack`，杜绝提示音回灌麦克风引发 VAD 误打断。

---

## 5. 代码资产清单与接入索引

- **纯 Kotlin 令牌与状态机（零 Android 依赖，纯 JVM 门禁覆盖）**
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/theme/MarsThemeTokens.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/timeline/MarsTimelineCardSpec.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/timeline/PriceTableModel.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/composer/ComposerMorphMachine.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/composer/WaveformEnvelope.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/edge/EdgePanelModel.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/input/HardwareKeyChordDetector.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/feedback/MarsFeedbackCue.kt`
- **原生 Android View / Drawable / 控制器封装**
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/theme/MarsThemeController.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/widget/MarsDrawables.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/widget/MarsTopBarView.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/widget/MarsDualModeComposerView.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/widget/MarsVoiceWaveformView.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/widget/MarsEdgePanelOverlayView.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/widget/MarsPriceTableCardView.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/ui/widget/MarsTimelineCardViews.kt`
  - `app/src/main/kotlin/org/mobileagent/v2/app/feedback/AndroidMarsFeedbackEngine.kt`
- **Android XML 资源套系**
  - `app/src/main/res/values/mars_colors.xml` & `app/src/main/res/values-night/mars_colors.xml`
  - `app/src/main/res/values/mars_dimens.xml`、`mars_motion.xml`、`mars_themes.xml` & `values-night/mars_themes.xml`
  - `app/src/main/res/drawable/mars_bg_*.xml`（19 个圆角卡片、不对称气泡、语义徽标、急停胶囊与侧边栏手柄 Drawable）

---

## 6. 反“AI 塑料味”视觉纪律与交互自检守则（Android View/XML 约束）

> 单一事实源声明：色彩数值一律以 `MarsThemeTokens.kt` 与 `res/values*/mars_colors.xml` 中的暖炭黑 / 暖纸米 / 火星陶土色系为准。

### 6.1 克制用色与材质边界

- **60-30-10 表面纪律**：大面积区域仅使用 `bgCanvas` / `bgSurface` / `bgSurfaceAlt` 三阶中性暖色调拉开层次；单屏高饱和主强调色（`accentPrimary`）仅用于 1 处核心行动点或活跃运行状态，禁止多色标签并排堆砌。
- **渐变严控**：`MARS_ATMOSPHERE_GRADIENT` 仅允许用于极低干扰的氛围场景（如语音连线微光、顶栏/输入舱激活态细边或空态视觉点缀），严禁作为时间线卡片、普通按钮、气泡或弹窗背景。
- **拒绝“卡片套卡片”**：同一时间线项内最多允许 2 层容器嵌套（`bgSurface` 卡片 + 内部 `bgSurfaceAlt` 摘要条或斑马行），优先依靠留白、`textPrimary / textSecondary` 对比与 `1dp borderSubtle` 建立分组，禁止给每个子字段套圆角框或叠加厚重 `elevation` 投影。
- **材质降级一致**：所有新卡片与浮层必须接入 `MarsMatteSurfacePolicy.resolve(...)`，在 `reducedMotion`、`elderCare` 或第三方覆盖层场景下自动切入 `DEGRADED_HIGH_CONTRAST`（实底高对比边框、关闭氛围脉冲、去冗余阴影）。

### 6.2 信息层级与 6.2 寸单屏节奏

- **拉大标题与正文反差**：`MarsType.TITLE_SP = 16sp`，正文 `15sp Regular`，辅助时间戳与元数据收束至 `12sp + textSecondary`；卡片主标题使用 `16sp Medium/SemiBold + textPrimary`；所有金额、耗时、步骤序号必须启用 `fontFeatureSettings = "tnum"`。
- **单屏单一视觉重心**：任意时间线卡片默认仅暴露 1 个核心结论与最多 2 个操作按钮（主操作 `primaryActionFill` / 危险操作 `dangerFill`，次操作退为描边或文字链），过程日志与长参数默认折叠，避免首屏文字墙。
- **触控与留白网格**：间距严格取自 `4dp` / `8dp` 基准或已有 `MarsDimens` 常量；所有可点击控件最小热区 `>= 48dp × 48dp`（视觉胶囊允许 `28dp–32dp`，须通过父容器或 `TouchDelegate` 补足热区）。

### 6.3 图标风格统一规约（Filled vs. Lucide Stroke）

- **禁止同栏混用**：现有 7 个 `ic_mars_*.xml` 为实心填充矢量，若后续按需引入 Lucide SVG（`24×24 viewport`，均匀线性描边）转为 Android `VectorDrawable`，同一视觉容器内（顶栏、输入舱、同一张卡片或四联胶囊）严禁实心与细线图标混排。
- **统一样式参数**：新引入的线性 VectorDrawable 统一为 `24dp × 24dp`、`strokeWidth="1.75"` 或 `"2"`、`strokeLineCap="round"`、`strokeLineJoin="round"`，不写死颜色，由运行态通过 `tint` 绑定 `textPrimary / textSecondary / ink*`；每个引入的 Lucide 图标须在资源注释或文档保留 ISC 声明。

### 6.4 交付前 5 态完备性门禁

任意新增或改版的 UI 组件在提交前必须显式覆盖以下 5 种状态：

1. **正常态**：主次层级清晰、中英文混排与数字对齐无破版；
2. **空态**：提供明确引导文案与单一行动入口；
3. **加载 / 运行态**：保持高度稳定防布局抖动，遵守 `ANIMATOR_DURATION_SCALE == 0f` 零帧降级；
4. **报错 / 拦截态**：清晰区分 `accentWarning`（可恢复/人工接手）与 `accentDanger`（Gate 1 阻断/急停），给出明确下一步动作；
5. **极端数据态**：超长单行文本（`ellipsize="end"` + `maxLines`）、大额价格（`¥99,999.00`）、多步骤折叠及系统字体放大（`1.3x` / 适老模式）下不截断核心按钮与 `48dp` 热区。
