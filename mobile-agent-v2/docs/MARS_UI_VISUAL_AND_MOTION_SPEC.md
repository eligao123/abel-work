# Abel（Android）& Mars Ops（Web）UI/UX 全量设计规范 v2

> **单一事实源**：本规范统一管理 **Abel (`mobile-agent-v2`)** 原生 Android View/XML 客户端与 **Mars Ops (`mars-ops/mars_ops/web/`)** Web 控制台的 Design Tokens、响应式栅格、8 大原生动效/微交互原理与 `degraded` 性能降级总开关。所有底层安全内核（`core-kernel/`、`core-spi/`、`native-rust/`）保持严格不变。

---

## 1. 色彩、液态玻璃与护眼语义色（`MarsThemeTokens.kt` ↔ `res/values*/mars_colors.xml`）

- **零纯黑 / 零纯白**：避开 `#000000` 与 `#FFFFFF`，降低 OLED 拖影与眩光。
- **中性砚黑/宣纸画布 + 克制低饱和语义色**：结构层严格中性单色（`chroma <= 5`），状态语义色（成功 / 警示 / 危险）满足 WCAG AA（图形 `>= 3.0:1`，文本 `>= 4.5:1`）。
- **Liquid Glass 液态玻璃槽位**（仅用于顶栏、底部浮动输入框、`+` 工具面板与模态浮层）：
  - `glassSurface`：深色 `#CC1E1E1C` / 浅色 `#D6EFEFED`
  - `glassBorder`：深色 `#24F2F2EF` / 浅色 `#1F181817`
  - `glassSheen`：深色 `#14F2F2EF` / 浅色 `#B8F5F5F3`
  - **API 31+ 且 `!degraded`**：启用轻量磨砂与可选 `RenderEffect` 背景模糊（禁止模糊前景文字）。
  - **API < 31（如 `workstation` API 28）或 `degraded == true`**：自动回退为不透明 `MarsMatteSurfacePolicy` 实底，零 GPU 模糊开销。

| 语义槽位 | 砚黑深色 (`values-night`) | 宣纸浅色 (`values`) | 用途 |
| :--- | :--- | :--- | :--- |
| `bgCanvas` | `#141413` | `#F7F7F5` | 全局画布 |
| `bgSurface` | `#1E1E1C` | `#EFEFED` | 卡片、抽屉、AI 表面 |
| `bgSurfaceAlt` | `#292927` | `#E5E5E2` | 斑马行、胶囊底、次级面板 |
| `borderSubtle` / `border` | `#343431` / `#545450` | `#D4D4D0` / `#ADADAB` | `1dp` 细描边 |
| `textPrimary` | `#F2F2EF`（暖夜 `#E5E5E2`） | `#181817` | 正文、标题、数值 |
| `textSecondary` / `textHint` | `#B3B3AE` / `#7A7A75` | `#5C5C58` / `#8A8A85` | 辅助信息、占位符 |
| `accentSuccess` / `inkSuccess` | `#6FB889` / `#86CC9F` | `#2E7D4F` / `#21633D` | 完成、连通、正向偏离 |
| `accentWarning` / `inkWarning` | `#D9A76C` / `#E4B985` | `#8C5E22` / `#6E4715` | Gate 2 确认、警示提示 |
| `accentDanger` / `inkDanger` | `#E07272` / `#EC8E8E` | `#C63B3B` / `#9E2626` | 阻断、错误、负向偏离 |
| `dangerFill` / `onFill` | `#E07272` / `#161615` | `#B83232` / `#F5F5F3` | 危险实心填充及反白字 |

---

## 2. 4dp/8dp 间距刻度、字阶与 MD3 自适应断点

### 2.1 新旧 Design Tokens 对照

| Token | 旧值 | v2 新值 | 规范依据 |
| :--- | :---: | :---: | :--- |
| `SPACE_XXS..XL` | 无 | `4 / 8 / 12 / 16 / 24 / 32dp` | MD3 / Fluent 2 / Carbon / Atlassian |
| `SCREEN_GUTTER_DP` | `12dp` | `16dp` | MD3 紧凑屏标准边距 |
| `TIMELINE_ITEM_GAP_DP` | `10dp` | `12dp` | 4dp 网格对齐 |
| `CARD_PADDING_H_DP / V_DP` | `14 / 12dp` | `16 / 12dp` | Apple HIG 留白节奏 |
| `CARD_RADIUS_DP` | `14dp` | `16dp` | Apple HIG / MD3 统一圆角 |
| `TABLE_RADIUS_DP` | `10dp` | `12dp` | 4dp 网格对齐 |
| `MarsType.DISPLAY_SP` | 硬编码 `28sp` | `24sp` | 首屏问候主标题 |
| `MarsType.PAGE_TITLE_SP` | 无 | `18sp` | 顶栏 / 页面主标题 |
| `MarsType.TITLE_SP` | `16sp` | `16sp` | 卡片标题 |
| `MarsType.BODY_SP` | `15sp` | `14sp` | 正文 |
| `MarsType.TABLE_SP / CAPTION_SP / BADGE_SP` | `13 / 12 / 11sp` | `13 / 12 / 11sp` | 表格 / 辅助 / 徽标 |
| `PRIMARY_DECEL` | `(0.05, 0.7, 0.1, 1)` | `(0.22, 1.0, 0.36, 1.0)` | 主展开 / 收尾精密缓动 |
| `QUICK_SWITCH` | `(0.2, 0.0, 0.0, 1)` | `(0.4, 0.0, 0.2, 1.0)` | 快速切换缓动 |

所有金额、行情、偏离度、耗时、步数、Token、版本号强制 `fontFeatureSettings = "tnum"`。所有可点击控件热区 `>= 48×48dp`。

### 2.2 MD3 自适应断点（`ResponsiveContentLayoutPolicy`）

| WindowSizeClass | 宽度区间 | 典型设备 | 布局策略 |
| :--- | :--- | :--- | :--- |
| `COMPACT` | `< 600dp` | S24 竖屏 | 单栏流式，`16dp` 页边距 |
| `MEDIUM` | `600–839dp` | DeX 分屏 / 折叠屏内屏 | 居中主列（上限 `640dp`） |
| `EXPANDED` | `>= 840dp` | DeX 宽屏 / 平板 | 居中宽主列 + 侧边工作台 |

---

## 3. 8 大原生动效与微交互体系及 `degraded` 降级矩阵

| 原理 | Android 原生实现 | 标准态 | `degraded` 降级态 |
| :--- | :--- | :--- | :--- |
| **1. Liquid Glass** | `MarsLiquidGlass` (`ui/motion/MarsMotionKit.kt`) | API 31+ 半透明磨砂 + 高光描边（可选 `RenderEffect`） | 实底高对比，零模糊 |
| **2. Motion** | `MarsSpringPhysics` / `MarsSpringAnimator` / `beginSpringTransition` | 阻尼弹簧 + 相邻元素平滑让位 | `0ms` 瞬时直达 |
| **3. NumberFlow** | `TabularTickerTextView` + `TabularTickerDiff` | 逐位垂直滚动切换（小数点/单位锚定） | 直接切字，保留 `tnum` |
| **4. dnd-kit** | `MarsDragSortController` + `DragSortGeometry` | 抬起 `1.03f` + 提前让位 + 轻震落位 | 取消缩放，直接换位 |
| **5. Animate UI** | `attachSpringPress(0.96f)` + `SpringStateButton` | `0.96 → 1.0` 回弹 + 空闲/加载/勾号三态 | 静态图标瞬切 |
| **6. React Bits** | `MarsHeadlineReveal` + `AmbientSheenDrawable` | 克制渐显入场 + 极低功耗静态微渐变/呼吸光泽 | 纯色画布，零动画 |
| **7. Magic UI** | `ShimmerProgressBarView` + `MarsCopyFeedback` | 对角流光进度条 + 一键复制切勾号 | 纯色条，静态勾号 |
| **8. Bézier Easing** | `PRIMARY_DECEL (0.22,1,0.36,1)` / `QUICK_SWITCH (0.4,0,0.2,1)` | 精密 `PathInterpolator` | 瞬时完成 |

---

## 4. Mars Ops Web 24 栏控制台规范（`mars-ops/mars_ops/web/`）

- **栅格体系**：IBM Carbon / Ant Design **24 栏 CSS Grid**（`.grid-24`、`span-6/8/12/16/24`），响应式断点 `1200px / 960px / 640px`。
- **数据密度**：表格统一 `36px` 行高，数值列标记 `.num`（右对齐 + `font-variant-numeric: tabular-nums`）。
- **交互一致性**：吸顶毛玻璃顶栏（`backdrop-filter: blur(14px)`）、`body.degraded` 一键降级开关（持久化 `localStorage`）、代码块一键复制勾号微反馈、构建任务流光进度条。
