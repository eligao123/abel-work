# mars-node-daemon 远端执行联调说明

这份说明覆盖 Android S24 通过 ADB reverse 访问本机 `mars-node-daemon` 的联调路径，也适用于使用 HTTPS 隧道的远端节点。

## ADB reverse 联调

先确认 daemon 在开发机监听 `127.0.0.1:9420`，并确认设备已连接。

```bash
adb devices -l
adb -s <serial> reverse tcp:9420 tcp:9420
adb -s <serial> reverse --list
curl --connect-timeout 2 --max-time 4 \
  -sS -o /dev/null \
  -w 'healthz HTTP %{http_code}\n' \
  http://127.0.0.1:9420/healthz
```

预期结果是 reverse 列表包含 `tcp:9420 tcp:9420`，`/healthz` 返回 2xx。未携带凭据访问任一 `/v1/*` 路径应返回 401，探测时不要把真实 shared key 放入命令行或日志。

```bash
curl --connect-timeout 2 --max-time 4 \
  -sS -o /dev/null \
  -w 'unauthenticated v1 HTTP %{http_code}\n' \
  http://127.0.0.1:9420/v1/tasks/healthcheck
```

在 S24 设置页打开“远程受审工作站（mars-node-daemon）”，填写以下内容。

- 节点 ID 使用实际 daemon 节点名，默认值为 `wsl-audited-node`
- 节点地址使用 `http://127.0.0.1:9420`
- 在密码掩码输入框中手工填写 daemon `node.json` 的 `shared_key`
- 点击“测试连接”，预期显示 `/healthz` 可达且 `/v1` 鉴权通过

在 S24 配好文本模型后，回到主对话发送 `/remote 列出当前受审工作区的文件（含隐藏文件）`。时间线应展示 `command = ["ls","-la"]`、默认受审工作区和确认码。发送预览里的 `/remote-confirm <确认码>` 后，观察 daemon 计划、进度和最终交付卡。确认前可以发送 `/remote-cancel`。普通聊天不触发这条路由。

该入口支持 `pwd`、有限的 `ls` 参数和受审 Git 仓库的 `git status`，脚本和写操作会被拒绝。Git 状态应在可信的受审仓库中验证。节点成功事件当前返回产物元数据，联调应以状态和卡片为准。若时间线上出现节点询问，按提示发送 `/remote-answer <任务编号> <回答>`。若收到审批请求，使用时间线审批卡。不要在对话中填写凭据。

联调结束后可以移除端口转发。

```bash
adb -s <serial> reverse --remove tcp:9420
```

## HTTPS 隧道联调

隧道地址必须使用 `https://`。客户端会拒绝公网明文 HTTP 地址，`http://` 仅允许 `127.0.0.1` 和 `localhost` 回环地址。

在设置页填写隧道 HTTPS 地址和 shared key，执行“测试连接”，然后运行一个明确命令任务。确认以下结果。

- `/healthz` 返回 2xx
- `/v1` 请求通过 Bearer 鉴权
- 任务状态查询可用
- SSE 事件可以持续接收，断线重连后能够从上次序号继续
- answer、approve、cancel 操作分别到达对应 daemon 路由

shared key 只应通过 S24 设置页的密码输入框或受控的本地凭据注入方式提供。不要将真实 token 写入仓库、脚本、shell 历史、日志、截图或问题单。

## 故障定位

- `/healthz` 非 2xx 或连接失败时，先检查 daemon 监听地址、端口和 ADB reverse 状态
- `/healthz` 正常而测试连接提示 401 时，重新核对 shared key，避免把前后空格一并粘贴
- SSE 无事件时，检查任务 ID、daemon 日志中的事件序号以及隧道是否允许长连接
- 需要恢复本机默认行为时，关闭设置页中的远程节点开关，客户端会回退到本机 Workstation backend
