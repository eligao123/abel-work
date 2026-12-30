# Abel Work

**中文** | [English](README.en.md)

当前版本：v3.6.3

**Abel Work** 是一个隐私优先、开箱即用的 **Android 自主 AI 助手 + 端到端加密电脑控制** 工具。

无需 Root，手机端即可通过无障碍服务自主完成点外卖、跨店比价与多步屏幕操作，支持拍照直出、实时语音、对话框即时切换模型、本地离线大模型与主动守望提醒；同时可通过 `iroh` P2P 端到端加密通道安全连接你的 Linux 电脑，在手机上发起 `/pc` 工作区任务、实时查看流式日志，并按需使用只读的 `DesktopEye` 扩展观测桌面窗口。

> **Beta 状态声明**：当前为公开测试版本，协议、配对票据格式、扩展接口与界面可能随迭代调整。请仅用于非关键任务，并妥善保留重要数据备份。

---

## Abel 可以帮你做什么？

| 能力域 | 你可以直接说 / 做 | 核心机制与保障 |
| --- | --- | --- |
| **自主手机操作（Mode 1 GUI Agent）** | “帮我在美团点一份最便宜的冰美式”“帮我打开某应用筛选并加入购物车” | 无 Root 无障碍驱动、L1 熟路世界模型加速、多轮提示词前缀缓存、按需视觉预取、SSE 流式保活 |
| **多模态对话与即时切模** | 拍照提问、相册/文件分析、对话中随时切换 `gpt` / `claude` / `deepseek` / 自定义中转模型 | 输入框左侧 `+` 面板顶部一键直切、自动刷新模型列表、自动剥离照片 EXIF 隐私信息 |
| **双模语音交互** | 按麦克风快速听写转文字，或点声波按钮开启全双工实时语音通话 | 空框默认声波通话，输入文字自动变发送；通话中可随时「切打字」插话且不断连 |
| **个人助理与主动守望** | 看屏总结、会议纪要录制、结构化研报、任务示教（Teach）、定时盯消息/价格提醒 | 有变化才提醒，支持灵动岛通知、记忆中枢归档、长辈/关怀大字模式 |
| **MA60 行情观察** | 拖动排序自选标的、实时查看 MA60 偏离度与状态 | 等宽数字（`tnum`）逐位垂直滚动、长按拖拽排序、一键复制校验哈希 |
| **端到端加密控电脑（`/pc`）** | `/pc run -- echo "hello"`、跑脚本/编译/查日志、可选只读桌面截图 | `iroh` P2P 加密直连（**零云端账号、零 API Key**），扫码核对指纹配对、实时流式回传日志 |
| **离线运行与 BYOK 隐私** | 断网对话、离线语音识别、本地知识检索 | API Key 仅存本机 Android Keystore；支持 `Sherpa-ONNX` 离线 ASR 与 GGUF 离线大模型 |

### 本版亮点（v3.6.3）

- **Windows 原生 `DesktopEye` 只读桌面观测与高 DPI 归一化（阶段 B）**
  - [desktop_eye.py](extensions/desktop-eye/desktop_eye.py) 新增纯标准库 `ctypes` 的 `win32` 后端：Per-Monitor-V2 DPI 感知、`DwmGetWindowAttribute` 物理/逻辑双坐标归一化、`PrintWindow` / `BitBlt` 单窗抓屏（纯 Python PNG 编码，零第三方依赖），以及 Windows 敏感窗口（UAC `consent.exe`、`CredentialUIBroker` / Windows Hello、`BitLocker`、`InPrivate` 等）抓屏前 fail-closed 拦截。
  - `abel-hostd` 扩展执行器补齐 Windows `.py` 直调 `python`、最小系统环境变量白名单与 `taskkill /T /F` 急停回收。
- **原生 Windows 配对与 `/pc` 任务控制（阶段 A）**
  - 完成 `abel-hostd` 在 `x86_64-pc-windows-msvc` 下的跨平台抽象与 fail-closed 边界（`uds_ipc`、`proxy/server`、`uds_bridge`、`agent_runner`、`sandbox/readback` 与 `supervisor` `taskkill` 进程树回收）。
  - 公开仓 CI/Release 工作流模板新增 `windows-latest` 构建与 `abel-hostd-windows-x86_64.zip` 打包流程（Windows 桌面观测 `DesktopEye` 与 Linux `bwrap` 编码沙盒暂归阶段 B，当前在 Windows 上 fail-closed）。
- **聊天内实时视频生成进度卡 & 预算放宽**
  - 新增四阶段实时渲染进度卡（`素材 → 配音 → 渲染 → 封装`、流光进度条、等宽滚动百分比与 `>= 48dp` 停止按钮）；视频/分镜追问（如 `OK 没问题`、`继续生成视频`）默认留在对话通道继续推进。
  - 单任务 Token 预算档位提升至 `500k / 2M（默认）/ 20M（不限）`，单任务步数 `128`、日上限 `50M / 1024 步`、工作站默认 `40` 轮。
- **复制对话 ID 与跨会话继承上下文**
  - 侧边栏新增 **「按 ID 继承」** 入口与当前会话短 ID 提示，长按会话可一键 **「复制对话 ID」** 或 **「新对话继承此对话」**。
  - 修复交付卡片 `runId` 误脱敏导致「保留项目变更」点击无响应的问题（兼容历史脱敏 ID 确认/回滚）。
- **全量 v2 UI/UX 重设计与护眼视觉体系**
  - 全新 **「液态玻璃 A」自适应图标**（对称建筑双柱 + 暖琥珀浮核，含 Android 13+ Material You 单色层）。
  - **砚黑深色 / 宣纸浅色** 双护眼主题，严守零纯黑纯白、MD3 `4dp / 8dp` 间距刻度、`>= 48×48dp` 触控热区、自适应 S24 竖屏与 DeX 分屏断点。
  - **Liquid Glass 磨砂浮层**（Android 12+ 原生支持，旧系统自动回退实底）与 **8 大原生动效**（贝塞尔精密缓动、弹簧布局让位、等宽数字滚动、拖拽排序、三态按钮、渐显标题与流光进度条），内置一键 **「性能降级模式（零模糊 · 零弹簧 · 省电）」**。
  - 完整保留 **3D 粒子星球首屏**（氛围微渐变位于底层，星球与星环全幅无遮挡）与原版沉浸语音态。
- **对话框 `+` 面板快捷切换模型**
  - 在聊天页点输入框左侧 **`+`**，顶部即可查看当前服务商与主力模型；点开弹出「切换对话模型」窗口，支持 **一键直切、自动/手动刷新模型列表、切换服务商、手动输入模型 ID**，无需跳回设置页、不打断当前对话。
- **模型配置与连接检测一体化**
  - 设置页「云端模型与凭据」内置 **「保存并检测连接」** 与 **「检测连接并拉取模型」** 三态按钮，保存密钥后自动检测连通性并拉取可用模型，状态点与提示就地展示。

---

## 安全架构与红线原则

Abel 将「能自主干活」与「绝不越权」拆成两层硬隔离：

- **Fail-Closed 安全内核（`:core-kernel` / `:core-spi`）**：确定性策略门（Gate 1）过滤危险动作与敏感信息脱水，高危/资金相关操作强制进入 **Gate 2 人工确认**，拒绝或超时默认失败关闭。
- **支付与高危动作必确认**：涉及提交订单、支付或不可逆系统操作时，仅停在确认页等待你本人授权，绝不静默下单或支付。
- **全局一键急停**：无论在文本执行、跨应用操作还是实时语音通话中，均支持随时一键冻结通道与中断任务。
- **隐私数据最小化**：相机拍照自动剥离 EXIF 元数据并清理临时文件；`DesktopEye` 在截图前校验活动窗口，命中密码管理器、隐私/无痕浏览、认证或解锁弹窗时立即拒拍并脱敏标题。

---

## 支持矩阵

| 组件 | 支持平台 / 架构 | 说明 |
| --- | --- | --- |
| **Abel Work Beta APK（`work.abel.beta`）** | Android 12+（API 31+），`arm64-v8a` | 可与正式版同机共存 |
| **`abel-hostd` 主机端** | Linux `x86_64` / Windows `x86_64`（Native Beta） | Linux 支持完整能力；Windows 支持配对、`/pc` 命令与流式日志（`bwrap` 编码沙盒仅 Linux） |
| **`DesktopEye` 扩展（可选）** | Linux `x86_64` / Windows `x86_64`（只读 Beta） | 只读活动窗口摘要与高 DPI 归一化单窗截图（含敏感窗口 fail-closed 拦截）；WSL2 无原生桌面 CLI 时走 `mock` 模式 |

当前暂不支持 macOS 主机、Windows 键鼠自动注入操控、Android x86 模拟器或 32 位设备。WSL2 环境下可正常使用 `/pc` 任务与流式日志，`DesktopEye` 会以 `mock` 模式返回模拟结果。

---

## 3 分钟快速上手

### 场景 A：Android 手机独立使用（AI 对话 + 自主控机）

1. 从本仓库 **Releases** 页面下载 `abel-work-v3.6.3-arm64.apk` 并安装（允许“安装未知应用”）。
2. 打开应用，进入 **设置 → 顶部连接状态栏（模型与智能编排）**（或点对话框左侧 `+` → 顶部模型条），填入兼容 OpenAI 的 HTTPS Base URL 与 API Key，点击 **「保存并检测连接」**。
3. 检测通过后，直接点击 **「主力模型」**（或在聊天页 `+` 面板顶部）选择模型。
4. 按首页提示开启 **Abel 无障碍服务**，即可开始对话、拍照发图、实时语音通话或让 Abel 代操作手机。

### 场景 B：配对控制 Linux / Windows 电脑

#### 1. 下载并校验

从本仓库 **Releases** 页面下载以下文件到同一目录：

- Linux 主机：`abel-hostd-linux-x86_64.tar.gz`；或 Windows 主机：`abel-hostd-windows-x86_64.zip`
- `abel-work-v3.6.3-arm64.apk`
- `desktop-eye-v0.1.0.tar.gz`（可选，仅 Linux 安装桌面观测扩展时需要）
- `SHA256SUMS.txt`

解压主机端并校验文件完整性（Linux）：

```bash
tar -xzf abel-hostd-linux-x86_64.tar.gz
chmod +x abel-hostd

# 校验已下载文件：
sha256sum -c --ignore-missing SHA256SUMS.txt
```

Windows PowerShell 解压与校验：

```powershell
Expand-Archive abel-hostd-windows-x86_64.zip -DestinationPath . -Force
Get-FileHash .\abel-hostd-windows-x86_64.zip -Algorithm SHA256
# 对照 SHA256SUMS.txt 中的哈希值一致后再运行
```

每行校验结果都应一致 / `OK`。若任一文件校验失败，请重新下载，切勿继续安装。

#### 2. 终端扫码配对并运行首条任务

```bash
# Linux
./abel-hostd up
```

```powershell
# Windows (PowerShell)
.\abel-hostd.exe up
```

终端会展示二维码、单行 `abel://p1/...` 配对链接与主机指纹。在手机 **Abel Work Beta** 的配对页面扫码（或粘贴链接），核对手机与电脑指纹一致后确认配对。

配对完成后，在手机端发送：

```text
/pc run -- echo "hello from abel"
```

任务卡片将实时流式输出日志；若网络短暂抖动，客户端会自动补齐日志缺口。后续新增设备可运行 `./abel-hostd --pair` 生成新的单次配对票据。

---

## 仓库模块结构

| 目录 | 说明 |
| --- | --- |
| `mobile-agent-v2/` | Android 主应用（Kotlin、纯原生 View、`:core-spi` / `:core-kernel` 安全内核与 `:app`） |
| `abel-hostd/` | Linux 主机守护进程（Rust，`iroh` 传输、任务调度、扩展管理与沙盒） |
| `abel-tunnel-jni/` | Android ↔ `abel-hostd` 加密隧道 Rust JNI 绑定 |
| `abel-embed-jni/` | 端侧向量 Embedding Rust JNI 绑定 |
| `abel-llm-jni/` | 本机离线大模型（GGUF）Rust JNI 绑定 |
| `extensions/desktop-eye/` | 可选只读桌面观测扩展（Python） |
| `extensions/local-rag/` | 可选本地 RAG 知识检索扩展（Python） |
| `catalog/` | 端侧模型与资源清单 |

---

## 本地开发与构建

Android 二进制依赖 `sherpa-onnx-2.0.3.aar` 不随 Git 提交；本地编译 Android 前，请在仓库根目录执行（自动校验 SHA-256）：

```bash
bash scripts/fetch_sherpa_onnx.sh
```

环境要求：**JDK 17**、Android SDK（API 35+）、Rust stable（含 `aarch64-linux-android` target）与 Python 3。

```bash
# Android 离线单元测试（示例）
cd mobile-agent-v2
./gradlew :app:testPublicBetaDebugUnitTest :core-kernel:test :core-spi:test --offline

# 主机端与 JNI 离线检查
cargo check --offline --manifest-path abel-hostd/Cargo.toml --features iroh-transport,llm-proxy,agent-sandbox
cargo check --offline --manifest-path abel-tunnel-jni/Cargo.toml
cargo test  --offline --manifest-path abel-embed-jni/Cargo.toml
```

---

## DesktopEye 只读桌面观测（可选）

`DesktopEye` 仅读取当前活动窗口摘要或单个窗口截图，**不模拟键鼠输入，也不修改桌面状态**。

1. 解压 `desktop-eye-v0.1.0.tar.gz` 得到 `desktop-eye/` 目录（含 `extension.json` 与 `desktop_eye.py`）。
2. 在主机扩展管理流程中依次完成 `ext.stage` → `ext.verify` → `ext.promote`。其中 `stage` 与 `promote` 均需先在手机端预览摘要并确认单次 `preview_token`；票据过期或重放会立即失败关闭。
3. 打开 **DesktopEye** 面板选择「窗口摘要」或「单窗截图」，确认单次预览票据后执行。

**隐私拒拍规则**：调用任何截图命令或 Win32 抓屏前，扩展会检查活动窗口的应用名、类名与标题；命中密码管理器、隐私/无痕浏览、认证或解锁对话框（含 Linux `pinentry`/`polkit` 与 Windows UAC `consent.exe`、Windows Hello、`BitLocker`、`InPrivate`）时立即 Fail-Closed 拒拍，并将标题替换为 `[REDACTED_SENSITIVE_WINDOW]`。请勿在预览中确认包含密码、验证码、私聊或财务信息的窗口截图。

---

## 卸载与清理

1. 在 Linux / Windows 电脑上停止运行中的任务并执行卸载：

```bash
# Linux：移除用户级服务、二进制、数据与缓存
./abel-hostd --uninstall

# 同时删除配置与配对信息
./abel-hostd --uninstall --purge-config
```

```powershell
# Windows (PowerShell)
.\abel-hostd.exe --uninstall
.\abel-hostd.exe --uninstall --purge-config
```

2. 如需手动确认清理残留目录：

```bash
ls -ld ~/.local/bin/abel-hostd \
  ~/.config/abel-hostd \
  ~/.local/share/abel-hostd \
  ~/.cache/abel-hostd \
  ~/.config/systemd/user/abel-hostd.service
```

3. 撤销其他已配对设备：运行 `./abel-hostd --peers` 查看列表，再执行 `./abel-hostd --revoke <peer_id>` 或 `./abel-hostd --revoke --all`。
4. 在 Android 手机 **设置 → 应用 → Abel Work Beta** 中卸载应用（包名 `work.abel.beta`）。

---

## BYOK、隐私与安全

- **直连电脑任务零 API Key**：`/pc` 工作区任务与流式日志走 P2P 端到端加密通道，无需云端账号或 LLM API Key。
- **AI 对话自带密钥（BYOK）**：手机端 AI 对话、选模与自主控机使用你在设置中填写的自备 API Key，仅加密保存在本机，不会随源码或公开仓库分发。
- **请勿外泄凭据**：首次配对务必核对终端与手机指纹；不要将配对链接、`pair_token`、API Key 或敏感截图贴到 Issue 或公开群组。
- **安全漏洞反馈**：请按照 [SECURITY.md](SECURITY.md) 私下报告。
- **开源协议**：见 [LICENSE](LICENSE)。
