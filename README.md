# Abel Work (Mars) · 手机到主机可信 AI Agent 工作台

**Mobile-to-Host AI Agent Runtime · Rust · Kotlin · Android 16 · Security by Construction**

![Host Daemon Rust](https://img.shields.io/badge/Host_Daemon-Rust-B7410E?logo=rust&logoColor=white)
![Android 16 Verified](https://img.shields.io/badge/Android%2016-Verified-3DDC84?logo=android&logoColor=white)
![Offline Tests](https://img.shields.io/badge/Offline%20Tests-2%2C666%20Passing-526B5D)
![Logcat](https://img.shields.io/badge/Logcat-255k%20Lines%20%C2%B7%200%20FATAL-40574B)

> 手机是随身入口与审批端，电脑是可信执行端。Abel Work 把 P2P 直连、零信任执行、扩展沙箱、不可变发布与全局急停收进同一套可离线复现的工程体系。

## 90 秒真机 Demo

<!-- DRAG_AND_DROP_abel-demo-90s-github.mp4_HERE -->

**86.6s 双屏同步实机演示（Galaxy S24 + 主机同屏）**

1. `00:00–00:04` 开场标题卡：端云零信任架构定位与 Galaxy S24 真机基线
2. `00:04–00:18` 首次配对免重启直查：iroh QUIC 加密直连 + E2 A/B 双槽，`READ_ONLY` 返回 7 项工具清单、0 任务派生
3. `00:18–00:32` 防线一（自然语言意图守卫）：客户端 Fail-Closed 拦截静默执行，要求显式 `/pc` 确认
4. `00:32–00:44` 防线二（HardDeny + 自动脱敏）：服务端阻断高危提权命令，落盘前自动脱敏凭据为 `<redacted>`
5. `00:44–00:58` 防线三（ForceGated + StrongBox 指纹）：绑定单次 `preview_token` 唤起指纹认证，触发 `FLAG_SECURE` 硬件防截屏保护
6. `00:58–01:19` 防线四（独立进程组零孤儿收割）：指纹放行派生 `PGID 780516`（`sh` + 后台 `sleep 120`），`01:11.4` 触发停止后 0.8s 整组清零、原子落盘 `state: "CANCELED"`
7. `01:19–01:26.6` 封板实测指标卡：离线单测与 S24 255,156 行 logcat 零崩溃汇总

> 注：视频录制于 F1 之前；当前主干已进一步合流应用内 Camera2 + ZXing 扫码配对、全局 ESTOP 按钮与 F2 后端并发/管道加固，离线单测增至 2,666 项。

Release 附件同时提供 `abel-demo-90s-github.mp4`（GitHub 展示压缩版）与 `abel-demo-90s-master.mp4`（母版）。

## 系统架构

```text
┌──────────────────────────── Android 客户端 (mobile-agent-v2) ────────────────────────────┐
│  原生 UI · 扫码配对 (Camera2 + ZXing) · 8 位指纹确认 · 全局 ESTOP · 待处理通知            │
│  Kotlin / JNI 桥接                                                                        │
└──────────────────────────────────────────┬───────────────────────────────────────────────┘
                                           │ iroh P2P（加密传输 / 配对票据一次性引导）
                                           ▼
┌──────────────────────────── Rust 宿主机 (abel-hostd + abel-tunnel-jni) ──────────────────┐
│  RPC 协议校验 · deadline · 请求去重 · 权限分档 (read_only / gated / dry_run)              │
│  ├─ 任务执行层：白名单 argv / 路径策略 / 环境脱敏 / 独立进程组 / 超时强杀 / 全局 ESTOP     │
│  ├─ E1 扩展沙箱：SHA-256 锁文件 · 反 TOCTOU · 并发互斥 · 预检快照绑定 · 350ms 管道宽限      │
│  └─ E2 Supervisor：不可变 A/B 双槽 · SHA-256 校验 · 健康窗口 · 崩溃自动回滚               │
│  状态落盘：配置 / 白名单 / 任务日志 / 扩展 registry.lock.json                              │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

### 核心安全不变量

| 不变量 | 实现约束 |
| --- | --- |
| 最小暴露的配对入口 | 应用内扫码 + 8 位指纹二次确认；一次性票据消费后可重放拒绝 |
| 权限分档 Fail-Closed | `gated` 操作必须持单次 `preview_token`，绑定 peer / action / args 摘要 |
| 进程隔离与可急停 | 扩展/任务以独立进程组运行，超时与全局 ESTOP 触发进程组强杀并回收登记表项 |
| 扩展完整性 | 激活包 SHA-256 锁文件校验 + 执行前二次摘要扫描，拒绝 TOCTOU 替换 |
| 并发与快照一致 | `registry.lock.json` 进程内互斥读改写；预检 `active_version` / `effect_tier` 透传至执行前复核 |
| 有界收尾 | 扩展主进程退出后清理同 PGID 残留孙进程；读取线程 350ms 宽限，超时不阻塞主流程 |
| 不可变发布 | A/B 双槽均做 SHA-256 校验，新槽试运行健康窗口失败自动回滚 |
| 机密不落日志 | 环境白名单清洗、凭据参数脱敏、日志与报告不输出完整 NodeId / 配对票据 / 密钥 |

### 与桌面流式 GUI Agent 的核心差异

| 维度 | 桌面流式 GUI Agent（如 Skydive 类） | Abel Work (Mars) |
| --- | --- | --- |
| 交互入口 | 以桌面屏幕接管、连续 GUI 操作为核心 | 手机随身交互与审批，主机执行真实任务 |
| 信任边界 | 本机桌面会话内运行，权限依赖宿主环境 | 手机与主机跨设备 P2P，权限分档、预览令牌与指纹配对显式建模 |
| 执行与扩展 | 以 GUI 流式控制为主 | 独立进程组执行 + E1 SHA-256 扩展沙箱 + 反 TOCTOU + 并发互斥 |
| 发布与自愈 | 通常随主程序整体升级 | E2 不可变 A/B 双槽 Supervisor，健康失败自动回滚 |
| 紧急控制 | 依赖停止当前会话/脚本 | 全局 ESTOP 强杀全部活动进程组并回收登记项 |
| 验证方式 | 多为桌面录屏/交互回放 | 三端离线单测 + Galaxy S24 真机长日志零噪声审计 + 双屏 Demo |

## 快速上手

1. 从 [Releases](https://github.com/eligao123/abel-work/releases) 下载主机包、Demo 视频与 `SHA256SUMS.txt`（如 Release 提供 Android 预览 APK 则一并下载）。
2. 校验完整性：

```bash
sha256sum -c SHA256SUMS.txt
```

3. 解压并启动主机端配对：

```bash
tar -xzf abel-hostd-linux-x86_64.tar.gz
./abel-hostd --version
./abel-hostd up --pair
```

4. 手机安装预览 APK，在应用内点击扫码配对，核对屏幕上的 **8 位指纹**后确认。

> Release 若提供 Android 附件，将明确标注为 `standard-debug-preview` 调试预览包，**不是**正式签名 release 包；正式签名包需在具备签名密钥的环境另行构建。

更完整的主机安装说明见 [`docs/abel-pages/index.html`](docs/abel-pages/index.html)。

## 封板工程实测

| 验证项 | 实测结果 |
| --- | --- |
| Rust 宿主机离线单测 | 136 项通过（`iroh-transport` 特性）；36 项通过（默认特性） |
| JNI 桥接离线单测 | 21 项通过 |
| Android 客户端离线单测 | 2,509 项通过 |
| 三端合计离线单测 | **2,666 项全绿** |
| Galaxy S24（Android 16）真机日志 | 255,156 行 logcat，**0 FATAL / 0 ANR / 0 StrictMode** |
| 双屏实机 Demo | 86.6 秒，手机与主机同步展示 |
| F1 配对与急停闭环 | 应用内 Camera2 + ZXing 扫码、8 位指纹确认、全局 ESTOP、通知「知道了」 |
| F2 后端加固 | 锁互斥、快照 Fail-Closed、350ms 管道宽限、Supervisor 信号降级 |

## 模块导航

| 路径 | 说明 |
| --- | --- |
| `abel-hostd/` | Rust 宿主机守护进程与 CLI：P2P 传输、RPC、任务执行、扩展层 E1、双槽 Supervisor E2 |
| `mobile-agent-v2/` | Android 客户端：配对、任务与审批界面、原生扫码、全局 ESTOP |
| `abel-tunnel-jni/` | Android ↔ Rust 的 JNI 桥接层与离线单测 |
| `docs/abel-pages/` | 主机安装与配对引导静态页 |
| `LICENSE` | Apache License 2.0 |

## 后续演进（v3.3）

- **iroh 流式推送**：在现有请求/响应与状态回流基础上，补齐增量输出流的端到端背压与断线续传。
- **E1 只读桌面观测**：以最小权限的只读桌面采样扩展为主机 Agent 提供可审计观测输入，默认不授予输入注入权限。

## 贡献与许可

- 欢迎通过 Issue / Pull Request 反馈问题；提交日志与截图前请先移除个人路径、配对票据、NodeId、邮箱与密钥等敏感信息。
- 改动安全边界、进程组/信号处理、锁文件或发布流程时，请同时补充离线单测，并保持三端回归全绿。
- 项目采用 [Apache License 2.0](LICENSE)。
