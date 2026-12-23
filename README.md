# Abel Work（公开 Beta）

当前导出：v3.4.0-beta.1

Abel Work 让你用 Android 手机通过端到端加密的 iroh P2P 通道控制自己的 Linux 电脑：在电脑工作区执行任务、在手机端查看流式日志，并在需要时使用只读的 `DesktopEye` 扩展预览桌面窗口。直连电脑任务不依赖云端账号或 API Key。

## Beta 状态与支持矩阵

> **Beta 状态声明**：这是公开测试版本，协议、配对票据格式、扩展接口与界面可能在不预先通知的情况下调整。请仅用于非关键任务，并自行保留重要数据备份。

| 组件 | 支持平台 / 架构 | 说明 |
| --- | --- | --- |
| Abel Work Beta APK（`work.abel.beta`） | Android 12+（API 31+），arm64-v8a | 与正式版不同包名，可同机共存 |
| `abel-hostd` 主机端 | Linux x86_64 | 单进程主机守护程序，负责配对、任务与扩展 |
| `DesktopEye` 扩展（可选） | Linux x86_64 原生桌面会话 | 只读窗口摘要 / 单窗截图；WSL2 无原生桌面 CLI 时走 `mock` 模式，不读取真实桌面 |

当前不支持 Windows、macOS 主机、Android x86 模拟器或 32 位设备。Linux 主机需要可用的 `dbus` / 桌面会话（仅在使用 `DesktopEye` 真实采集时需要）；WSL2 中可以正常使用 `/pc` 任务与流式日志，`DesktopEye` 会以 mock 模式返回模拟结果。

## 3 分钟快速跑通

### 1. 下载并安装

从本仓库的 Releases 页面下载以下文件到同一目录：

- `abel-hostd-linux-x86_64.tar.gz`
- `abel-work-v3.4.0-beta.1-arm64.apk`
- `desktop-eye-v0.1.0.tar.gz`（可选，仅安装桌面观测扩展时需要）
- `SHA256SUMS.txt`

在 Linux 电脑上解压主机端并安装 APK 到 Android 手机：

```bash
tar -xzf abel-hostd-linux-x86_64.tar.gz
chmod +x abel-hostd
# 将 abel-work-v3.4.0-beta.1-arm64.apk 传到手机后允许“安装未知应用”并安装
```

### 2. 校验文件

在下载目录执行（如已下载全部 4 个文件）：

```bash
sha256sum -c SHA256SUMS.txt
```

如果跳过了可选的 `desktop-eye-v0.1.0.tar.gz`，改用以下命令只校验已下载的资产：

```bash
sha256sum -c --ignore-missing SHA256SUMS.txt
```

每一行都应显示 `OK`。只要有一项失败就重新下载对应文件，不要继续安装。`SHA256SUMS.txt` 使用纯文件名，不包含下载路径。

### 3. 终端扫码配对并跑首条流式日志任务

在 Linux 电脑的终端运行：

```bash
./abel-hostd up
```

终端会显示二维码、单行 `abel://p1/...` 配对链接以及主机指纹。打开手机上的 **Abel Work Beta**，进入配对页面扫描二维码（无法扫码时也可复制单行链接），核对手机与电脑显示的指纹一致后确认配对。

配对成功后，在 Abel Work Beta 中发起一条任务，例如：

```text
/pc run -- echo "hello from abel"
```

任务卡片会显示状态变化，并实时流式输出 stdout / stderr 日志；如果连接短暂抖动，客户端会自动补齐日志缺口。后续需要新增设备时，在电脑终端运行 `./abel-hostd --pair` 生成新的单次配对票据。

## 本地开发与构建 Android

Android 二进制依赖 `sherpa-onnx-2.0.3.aar` 不提交进 git；本地编译 Android 前请在仓库根目录执行 `bash scripts/fetch_sherpa_onnx.sh`（自动校验 SHA-256），CI/Release 会通过缓存与同一脚本自动准备该依赖。

## DesktopEye 只读桌面观测（可选）

`DesktopEye` 只读取当前活动窗口信息或单个窗口截图，不模拟键鼠输入，也不写被观测的桌面。

1. 解压 `desktop-eye-v0.1.0.tar.gz` 得到 `desktop-eye/` 扩展包目录（其中包含 `extension.json` 与 `desktop_eye.py`）。
2. 在 Abel Work 的主机扩展管理流程（或已配对设备发起的扩展 RPC）中依次完成 `ext.stage` → `ext.verify` → `ext.promote`。其中 `stage` 与 `promote` 是需要单次 `preview_token` 的高风险动作：先在手机端预览将要安装/启用的包摘要，再确认票据，票据过期或重复使用都会失败关闭。
3. 打开 Abel Work 的 DesktopEye 观测面板，选择“窗口摘要”或“单窗截图”。每次执行前都会先展示预览，只有确认本次单次票据后才会真正调用扩展。

**隐私拒拍规则**：扩展在启动任何截图命令之前，会检查活动窗口的应用名、窗口类名和标题；命中密码管理器、无痕/隐私浏览、认证或解锁对话框等敏感规则时立即 Fail-Closed 拒绝采集，并把窗口标题替换为 `[REDACTED_SENSITIVE_WINDOW]`。不要在预览中确认包含密码、验证码、聊天记录或财务信息的窗口截图。

**WSL2 说明**：WSL2 没有原生 Linux 桌面 CLI 时，`DesktopEye` 使用 `mock` 模式返回模拟窗口数据，不会读取 Windows 或 Linux 的真实桌面；请勿把 mock 输出当作真实屏幕内容。

## 卸载与清理

> **停止使用前先完成卸载**：先停止正在运行的任务，再按下面步骤清理主机端与手机端。

1. 在 Linux 电脑上运行内置卸载命令（会移除用户级服务、二进制、数据与缓存）：

```bash
./abel-hostd --uninstall
```

2. 如需同时删除配置目录与已保存的配对信息，运行：

```bash
./abel-hostd --uninstall --purge-config
```

3. 如曾手动运行或卸载命令无法覆盖当前路径，可再手动检查并删除以下本地目录与文件：

```bash
ls -ld ~/.local/bin/abel-hostd \
  ~/.config/abel-hostd \
  ~/.local/share/abel-hostd \
  ~/.cache/abel-hostd \
  ~/.config/systemd/user/abel-hostd.service
# 确认后按需删除：
rm -rf ~/.config/abel-hostd ~/.local/share/abel-hostd ~/.cache/abel-hostd
rm -f ~/.local/bin/abel-hostd ~/.config/systemd/user/abel-hostd.service
```

4. 在 Android 手机的“设置 → 应用 → Abel Work Beta”中卸载应用（包名 `work.abel.beta`），并在电脑上撤销其他已授权设备：`./abel-hostd --peers` 查看列表，`./abel-hostd --revoke <peer_id>` 或 `./abel-hostd --revoke --all`。

## BYOK 与隐私说明

- **直连电脑任务零 API Key**：通过 P2P 通道执行工作区任务（例如 `/pc run -- ...`）和查看流式日志不需要任何云端 LLM Key，也不依赖登录态。
- **AI 对话功能自带 Key（BYOK）**：手机端的 AI 对话/选模功能需要你在应用设置中填入自己的模型服务 API Key。密钥保存在手机本地加密配置中，不会随导出脚本或公开仓库分发。
- 首次配对请核对终端与手机显示的指纹；不要把配对链接、`pair_token`、API Key 或包含隐私内容的桌面截图分享到 Issue 或聊天群。安全问题请按 [SECURITY.md](SECURITY.md) 私下报告。
