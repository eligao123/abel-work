#!/usr/bin/env bash
set -euo pipefail

# One-click out-of-the-box selective backend deployment for Abel Work + optional RAG + Mars Ops.
# - Auto-detects or builds abel-hostd (with iroh-transport,llm-proxy,agent-sandbox) and installs to ~/.local/bin
# - Initializes private config/data/state dirs (0700) without printing or embedding any tokens/keys
# - Dynamically renders user-level systemd units (zero hardcoded paths) or falls back cleanly to nohup
# - Optionally wires local-rag extension, runs health checks, and launches QR pairing (--pair)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
XDG_CONFIG_ROOT="${XDG_CONFIG_HOME:-$HOME/.config}"
XDG_DATA_ROOT="${XDG_DATA_HOME:-$HOME/.local/share}"
XDG_STATE_ROOT="${XDG_STATE_HOME:-$HOME/.local/state}"
USER_SYSTEMD_DIR="${XDG_CONFIG_ROOT}/systemd/user"
HOSTD_CONFIG_DIR="${XDG_CONFIG_ROOT}/abel-hostd"
HOSTD_DATA_DIR="${XDG_DATA_ROOT}/abel-hostd"
HOSTD_STATE_DIR="${XDG_STATE_ROOT}/abel-hostd"
RAG_LINK_PATH="${HOSTD_DATA_DIR}/extensions/local-rag"

INSTALL_DIR="${HOME}/.local/bin"
MODULES=""
PROFILE=""
WORKSPACE_DIR=""
LABEL=""
OPS_PORT="9100"
OPS_HOST="127.0.0.1"
DRY_RUN=0
STATUS_ONLY=0
UNINSTALL_ONLY=0
REBUILD=0
OFFLINE=0
DO_PAIR=0
PAIR_SET=0
HOSTD_FEATURES="iroh-transport,llm-proxy,agent-sandbox"

usage() {
  cat <<'EOF'
用法：./scripts/deploy_abel_backend.sh [选项]

一键开箱部署模块：
  --modules <list>       逗号分隔模块列表：core（必选）、rag（本地文档检索）、ops（Mars Ops 后台）
  --profile <name>       预设组合：minimal（core）、standard（core,rag）、full（core,rag,ops）

构建与安装：
  --install-dir <DIR>    abel-hostd 安装目录（默认 ~/.local/bin）
  --rebuild              强制重新编译 abel-hostd（release，含直连/代理/沙箱特性）
  --offline              cargo 编译时附加 --offline

服务配置：
  --workspace-dir <DIR>  指定 abel-hostd 默认工作区目录（绝对路径）
  --label <NAME>         指定主机显示名称
  --ops-port <PORT>      Mars Ops 端口（1024-65535，默认 9100）
  --lan-ota              允许 Mars Ops 监听 0.0.0.0（供局域网手机访问 OTA；默认仅 127.0.0.1）

生命周期与配对：
  --pair                 部署并体检通过后立即触发 abel-hostd --pair 扫码配对
  --dry-run              仅预览完整部署计划与动态渲染的 unit，不写入任何目录
  --status               只读查看 core / rag / ops 状态与健康端点（绝不打印密钥）
  --uninstall            幂等停服并移除由本脚本生成的 unit、PID 与 RAG 软链（保留数据与代码）
  -h, --help             显示本帮助
EOF
}

die() {
  echo "ERR_DEPLOY: $*" >&2
  exit 2
}

validate_port() {
  local p="$1"
  [[ "$p" =~ ^[0-9]+$ ]] || die "端口必须为整数：$p"
  (( p >= 1024 && p <= 65535 )) || die "端口范围须为 1024..65535：$p"
}

detect_java_home() {
  if [[ -n "${MARS_OPS_JAVA_HOME:-}" && -d "$MARS_OPS_JAVA_HOME" ]]; then
    echo "$MARS_OPS_JAVA_HOME"
    return 0
  fi
  if [[ -n "${JAVA_HOME:-}" && -d "$JAVA_HOME" ]]; then
    echo "$JAVA_HOME"
    return 0
  fi
  if [[ -d "/usr/lib/jvm/java-17-openjdk-amd64" ]]; then
    echo "/usr/lib/jvm/java-17-openjdk-amd64"
    return 0
  fi
  if command -v javac >/dev/null 2>&1; then
    dirname "$(dirname "$(readlink -f "$(command -v javac)")")"
    return 0
  fi
  echo ""
}

has_user_systemd() {
  command -v systemctl >/dev/null 2>&1 && systemctl --user show-environment >/dev/null 2>&1
}

resolve_hostd_bin() {
  if [[ -n "${ABEL_HOSTD_BIN:-}" ]]; then
    echo "$ABEL_HOSTD_BIN"
    return 0
  fi
  if (( REBUILD == 0 )); then
    if [[ -x "${INSTALL_DIR}/abel-hostd" ]]; then
      echo "${INSTALL_DIR}/abel-hostd"
      return 0
    fi
    if command -v abel-hostd >/dev/null 2>&1; then
      command -v abel-hostd
      return 0
    fi
    if [[ -x "$REPO_ROOT/abel-hostd/target/release/abel-hostd" ]]; then
      echo "$REPO_ROOT/abel-hostd/target/release/abel-hostd"
      return 0
    fi
    if [[ -x "$REPO_ROOT/abel-hostd/target/debug/abel-hostd" ]]; then
      echo "$REPO_ROOT/abel-hostd/target/debug/abel-hostd"
      return 0
    fi
  fi
  echo "${INSTALL_DIR}/abel-hostd"
}

build_and_install_hostd() {
  local target_bin="${INSTALL_DIR}/abel-hostd"
  command -v cargo >/dev/null 2>&1 || die "未找到已编译的 abel-hostd 且系统缺少 cargo；请先安装 Rust 或通过 ABEL_HOSTD_BIN 指定二进制。"
  local cargo_args=(build --release --manifest-path "$REPO_ROOT/abel-hostd/Cargo.toml" --features "$HOSTD_FEATURES")
  (( OFFLINE == 1 )) && cargo_args+=(--offline)
  echo ">>> 正在编译 abel-hostd（features: ${HOSTD_FEATURES}）..."
  cargo "${cargo_args[@]}"
  local built="$REPO_ROOT/abel-hostd/target/release/abel-hostd"
  [[ -x "$built" ]] || die "编译完成后未找到可执行文件：$built"
  mkdir -p "$INSTALL_DIR"
  install -m 0755 "$built" "$target_bin"
  echo ">>> 已安装 abel-hostd -> $target_bin (0755)"
}

render_mars_ops_unit() {
  local java_home="$1"
  local ops_dir="$REPO_ROOT/mars-ops"
  cat <<EOF
[Unit]
Description=Mars Ops Local Diagnostics, OTA & Git Backend
After=network-online.target

[Service]
Type=simple
WorkingDirectory=${ops_dir}
Environment=PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
Environment=MARS_OPS_HOST=${OPS_HOST}
Environment=MARS_OPS_PORT=${OPS_PORT}
${java_home:+Environment=MARS_OPS_JAVA_HOME=${java_home}}
ExecStart=${ops_dir}/run.sh --host ${OPS_HOST} --port ${OPS_PORT}
Restart=on-failure
RestartSec=3

[Install]
WantedBy=default.target
EOF
}

show_status() {
  echo "=== Abel 电脑后台状态（只读） ==="
  local bin
  bin="$(resolve_hostd_bin)"
  if [[ -x "$bin" ]]; then
    echo "  core (abel-hostd bin): installed ($bin)"
  else
    echo "  core (abel-hostd bin): missing ($bin)"
  fi
  if has_user_systemd; then
    echo "  core (systemd): $(systemctl --user is-active abel-hostd.service 2>/dev/null || echo "inactive/not-installed")"
    echo "  ops  (systemd): $(systemctl --user is-active mars-ops.service 2>/dev/null || echo "inactive/not-installed")"
  else
    local hostd_pid_state="not-running"
    local ops_pid_state="not-running"
    if [[ -f "${HOSTD_STATE_DIR}/abel-hostd.pid" ]]; then
      local hp
      hp="$(cat "${HOSTD_STATE_DIR}/abel-hostd.pid" 2>/dev/null || true)"
      [[ -n "$hp" ]] && kill -0 "$hp" 2>/dev/null && hostd_pid_state="running (pid=$hp)"
    fi
    if [[ -f "${HOSTD_STATE_DIR}/mars-ops.pid" ]]; then
      local op
      op="$(cat "${HOSTD_STATE_DIR}/mars-ops.pid" 2>/dev/null || true)"
      [[ -n "$op" ]] && kill -0 "$op" 2>/dev/null && ops_pid_state="running (pid=$op)"
    fi
    echo "  core (nohup): $hostd_pid_state"
    echo "  ops  (nohup): $ops_pid_state"
  fi
  if [[ -L "$RAG_LINK_PATH" ]]; then
    echo "  rag  (extension): linked -> $(readlink "$RAG_LINK_PATH")"
  else
    echo "  rag  (extension): not-linked"
  fi
  if command -v curl >/dev/null 2>&1; then
    if curl -sf --max-time 2 "http://127.0.0.1:${OPS_PORT}/api/v1/health" >/dev/null 2>&1; then
      echo "  ops  health (127.0.0.1:${OPS_PORT}): ok"
    else
      echo "  ops  health (127.0.0.1:${OPS_PORT}): unreachable"
    fi
  fi
}

do_uninstall() {
  echo "=== 正在卸载 Abel 电脑后台服务（保留用户数据与代码） ==="
  if has_user_systemd; then
    for unit in abel-hostd.service mars-ops.service; do
      systemctl --user disable --now "$unit" >/dev/null 2>&1 || true
      if [[ -f "${USER_SYSTEMD_DIR}/${unit}" ]]; then
        rm -f "${USER_SYSTEMD_DIR}/${unit}"
        echo "  已移除 ${USER_SYSTEMD_DIR}/${unit}"
      fi
    done
    systemctl --user daemon-reload >/dev/null 2>&1 || true
  fi
  for name in abel-hostd mars-ops; do
    local pf="${HOSTD_STATE_DIR}/${name}.pid"
    if [[ -f "$pf" ]]; then
      local pid
      pid="$(cat "$pf" 2>/dev/null || true)"
      if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
        kill "$pid" >/dev/null 2>&1 || true
      fi
      rm -f "$pf"
      echo "  已清理 ${pf}"
    fi
  done
  if [[ -L "$RAG_LINK_PATH" ]]; then
    rm -f "$RAG_LINK_PATH"
    echo "  已移除 RAG 软链 ${RAG_LINK_PATH}"
  fi
  echo "卸载完成。"
}

start_nohup_daemon() {
  local name="$1"
  shift
  local pid_file="${HOSTD_STATE_DIR}/${name}.pid"
  local log_file="${HOSTD_STATE_DIR}/${name}.log"
  if [[ -f "$pid_file" ]]; then
    local old_pid
    old_pid="$(cat "$pid_file" 2>/dev/null || true)"
    if [[ -n "$old_pid" ]] && kill -0 "$old_pid" 2>/dev/null; then
      kill "$old_pid" >/dev/null 2>&1 || true
      sleep 0.5 || true
    fi
  fi
  nohup "$@" >>"$log_file" 2>&1 </dev/null &
  echo $! >"$pid_file"
  chmod 0600 "$pid_file" "$log_file" 2>/dev/null || true
  echo ">>> 已以后台 nohup 启动 ${name} (pid=$(cat "$pid_file")，日志：${log_file})"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --modules)
      [[ $# -ge 2 ]] || die "--modules 需要参数"
      MODULES="$2"
      shift 2
      ;;
    --modules=*)
      MODULES="${1#--modules=}"
      shift
      ;;
    --profile)
      [[ $# -ge 2 ]] || die "--profile 需要参数"
      PROFILE="$2"
      shift 2
      ;;
    --profile=*)
      PROFILE="${1#--profile=}"
      shift
      ;;
    --install-dir)
      [[ $# -ge 2 ]] || die "--install-dir 需要参数"
      INSTALL_DIR="$2"
      shift 2
      ;;
    --install-dir=*)
      INSTALL_DIR="${1#--install-dir=}"
      shift
      ;;
    --workspace-dir)
      [[ $# -ge 2 ]] || die "--workspace-dir 需要参数"
      WORKSPACE_DIR="$2"
      shift 2
      ;;
    --workspace-dir=*)
      WORKSPACE_DIR="${1#--workspace-dir=}"
      shift
      ;;
    --label)
      [[ $# -ge 2 ]] || die "--label 需要参数"
      LABEL="$2"
      shift 2
      ;;
    --label=*)
      LABEL="${1#--label=}"
      shift
      ;;
    --ops-port)
      [[ $# -ge 2 ]] || die "--ops-port 需要参数"
      OPS_PORT="$2"
      shift 2
      ;;
    --ops-port=*)
      OPS_PORT="${1#--ops-port=}"
      shift
      ;;
    --lan-ota)
      OPS_HOST="0.0.0.0"
      shift
      ;;
    --rebuild)
      REBUILD=1
      shift
      ;;
    --offline)
      OFFLINE=1
      shift
      ;;
    --pair)
      DO_PAIR=1
      PAIR_SET=1
      shift
      ;;
    --dry-run)
      DRY_RUN=1
      shift
      ;;
    --status)
      STATUS_ONLY=1
      shift
      ;;
    --uninstall)
      UNINSTALL_ONLY=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      die "未知参数：$1"
      ;;
  esac
done

validate_port "$OPS_PORT"

if (( STATUS_ONLY == 1 )); then
  show_status
  exit 0
fi

if (( UNINSTALL_ONLY == 1 )); then
  do_uninstall
  exit 0
fi

if [[ -n "$WORKSPACE_DIR" && "$WORKSPACE_DIR" != /* ]]; then
  die "--workspace-dir 必须为绝对路径：$WORKSPACE_DIR"
fi

if [[ -n "$INSTALL_DIR" && "$INSTALL_DIR" != /* ]]; then
  die "--install-dir 必须为绝对路径：$INSTALL_DIR"
fi

if [[ -n "$PROFILE" ]]; then
  case "$PROFILE" in
    minimal) PROFILE_MODS="core" ;;
    standard) PROFILE_MODS="core,rag" ;;
    full) PROFILE_MODS="core,rag,ops" ;;
    *) die "不支持的 --profile：$PROFILE（可选 minimal / standard / full）" ;;
  esac
  if [[ -z "$MODULES" ]]; then
    MODULES="$PROFILE_MODS"
  else
    MODULES="${PROFILE_MODS},${MODULES}"
  fi
fi

if [[ -z "$MODULES" ]]; then
  if [[ -t 0 && DRY_RUN -eq 0 ]]; then
    echo "=== Abel 电脑后台一键开箱部署向导 ==="
    echo "核心电脑直连（core）为必选模块。"
    read -r -p "是否启用本地文档检索（rag）？[y/N] " ans_rag
    read -r -p "是否同时启用运维与更新控制台 Mars Ops（ops）？[y/N] " ans_ops
    MODULES="core"
    [[ "${ans_rag,,}" == "y" || "${ans_rag,,}" == "yes" ]] && MODULES="${MODULES},rag"
    [[ "${ans_ops,,}" == "y" || "${ans_ops,,}" == "yes" ]] && MODULES="${MODULES},ops"
  else
    MODULES="core"
  fi
fi

WITH_RAG=0
WITH_OPS=0
IFS=',' read -r -a raw_items <<< "$MODULES"
for item in "${raw_items[@]}"; do
  trimmed="$(echo "$item" | tr '[:upper:]' '[:lower:]' | xargs)"
  [[ -z "$trimmed" ]] && continue
  case "$trimmed" in
    core) ;;
    rag) WITH_RAG=1 ;;
    ops) WITH_OPS=1 ;;
    *) die "未知模块：$trimmed（仅支持 core, rag, ops）" ;;
  esac
done

RESOLVED_LIST=("core")
(( WITH_RAG == 1 )) && RESOLVED_LIST+=("rag")
(( WITH_OPS == 1 )) && RESOLVED_LIST+=("ops")
RESOLVED_CSV="$(IFS=','; echo "${RESOLVED_LIST[*]}")"

HOSTD_BIN="$(resolve_hostd_bin)"
NEED_BUILD=0
if (( REBUILD == 1 )) || [[ ! -x "$HOSTD_BIN" ]]; then
  NEED_BUILD=1
fi
JAVA_HOME_DETECTED="$(detect_java_home)"

SERVICE_ARGS=(service systemd --user --binary "$HOSTD_BIN")
[[ -n "$WORKSPACE_DIR" ]] && SERVICE_ARGS+=(--workspace-dir "$WORKSPACE_DIR")
[[ -n "$LABEL" ]] && SERVICE_ARGS+=(--label "$LABEL")
(( WITH_OPS == 1 )) && SERVICE_ARGS+=(--with-ops)

echo "=== Abel 电脑后台一键部署计划 ==="
echo "  模块组合：$RESOLVED_CSV"
echo "  仓库目录：$REPO_ROOT"
echo "  hostd 二进制：$HOSTD_BIN（需编译：$NEED_BUILD）"
echo "  私密目录：${HOSTD_CONFIG_DIR} / ${HOSTD_DATA_DIR} / ${HOSTD_STATE_DIR} (0700)"
echo "  systemd 用户目录：$USER_SYSTEMD_DIR"
echo "  本地文档检索（RAG）：$WITH_RAG"
echo "  Mars Ops：$WITH_OPS（监听 ${OPS_HOST}:${OPS_PORT}）"
echo "  完成后自动配对：$DO_PAIR"

if (( DRY_RUN == 1 )); then
  echo "--- DRY-RUN 预览（未修改任何文件或服务） ---"
  if (( NEED_BUILD == 1 )); then
    echo "  [1] 编译并安装 abel-hostd："
    echo "      cargo build --release --manifest-path ${REPO_ROOT}/abel-hostd/Cargo.toml --features ${HOSTD_FEATURES}$( (( OFFLINE == 1 )) && echo ' --offline' )"
    echo "      install -m 0755 -> ${INSTALL_DIR}/abel-hostd"
  else
    echo "  [1] 复用现有 abel-hostd：${HOSTD_BIN}"
  fi
  echo "  [2] 初始化 0700 目录：${HOSTD_CONFIG_DIR} ${HOSTD_DATA_DIR} ${HOSTD_STATE_DIR}"
  if (( WITH_RAG == 1 )); then
    echo "  [3] 链接 RAG 扩展：${REPO_ROOT}/extensions/local-rag -> ${RAG_LINK_PATH}"
  fi
  if (( WITH_OPS == 1 )); then
    echo "  [4] 动态渲染 ${USER_SYSTEMD_DIR}/mars-ops.service："
    render_mars_ops_unit "$JAVA_HOME_DETECTED" | sed 's/^/      /'
  fi
  echo "  [5] 动态渲染 ${USER_SYSTEMD_DIR}/abel-hostd.service："
  echo "      ${HOSTD_BIN} ${SERVICE_ARGS[*]} --output ${USER_SYSTEMD_DIR}/abel-hostd.service"
  echo "  [6] 优先启用 systemd --user（不可用时自动回退 nohup 后台启动）+ 健康体检"
  if (( DO_PAIR == 1 )); then
    echo "  [7] 自动启动扫码配对：${HOSTD_BIN} --pair"
  fi
  exit 0
fi

# 1. Build/install abel-hostd if missing or --rebuild requested.
if (( NEED_BUILD == 1 )); then
  build_and_install_hostd
  HOSTD_BIN="${INSTALL_DIR}/abel-hostd"
  SERVICE_ARGS=(service systemd --user --binary "$HOSTD_BIN")
  [[ -n "$WORKSPACE_DIR" ]] && SERVICE_ARGS+=(--workspace-dir "$WORKSPACE_DIR")
  [[ -n "$LABEL" ]] && SERVICE_ARGS+=(--label "$LABEL")
  (( WITH_OPS == 1 )) && SERVICE_ARGS+=(--with-ops)
fi

# 2. Initialize private state/config/data directories (0700).
mkdir -p "$HOSTD_CONFIG_DIR" "$HOSTD_DATA_DIR" "$HOSTD_STATE_DIR"
chmod 0700 "$HOSTD_CONFIG_DIR" "$HOSTD_DATA_DIR" "$HOSTD_STATE_DIR"

# 3. Wire optional local-rag extension.
if (( WITH_RAG == 1 )); then
  command -v python3 >/dev/null 2>&1 || die "启用 rag 模块需要 python3"
  RAG_SRC="$REPO_ROOT/extensions/local-rag"
  [[ -f "$RAG_SRC/extension.json" && -f "$RAG_SRC/local_rag.py" ]] || die "未找到完整的 local-rag 扩展：$RAG_SRC"
  mkdir -p "$(dirname "$RAG_LINK_PATH")"
  ln -sfn "$RAG_SRC" "$RAG_LINK_PATH"
  echo ">>> 已装配 local-rag 扩展 -> $RAG_LINK_PATH"
fi

# 4. Validate optional Mars Ops module prerequisites.
if (( WITH_OPS == 1 )); then
  command -v python3 >/dev/null 2>&1 || die "启用 ops 模块需要 python3"
  [[ -x "$REPO_ROOT/mars-ops/run.sh" ]] || die "未找到可执行的 Mars Ops 启动脚本：$REPO_ROOT/mars-ops/run.sh"
fi

# 5. Start services (systemd --user preferred, safe nohup fallback for non-systemd WSL/containers).
if has_user_systemd; then
  mkdir -p "$USER_SYSTEMD_DIR"
  if (( WITH_OPS == 1 )); then
    render_mars_ops_unit "$JAVA_HOME_DETECTED" >"${USER_SYSTEMD_DIR}/mars-ops.service"
    echo ">>> 已生成 ${USER_SYSTEMD_DIR}/mars-ops.service"
  fi
  "$HOSTD_BIN" "${SERVICE_ARGS[@]}" --output "${USER_SYSTEMD_DIR}/abel-hostd.service"
  systemctl --user daemon-reload
  if (( WITH_OPS == 1 )); then
    systemctl --user enable --now mars-ops.service
  fi
  systemctl --user enable --now abel-hostd.service
  if command -v loginctl >/dev/null 2>&1; then
    loginctl enable-linger "$USER" >/dev/null 2>&1 || echo "提示：未能自动开启 linger，退出登录后如需保活请手动执行：loginctl enable-linger \"\$USER\""
  fi
else
  echo ">>> 未检测到可用 systemd --user，自动回退至用户级 nohup 后台启动。"
  if (( WITH_OPS == 1 )); then
    MARS_OPS_HOST="$OPS_HOST" MARS_OPS_PORT="$OPS_PORT" MARS_OPS_JAVA_HOME="$JAVA_HOME_DETECTED" \
      start_nohup_daemon "mars-ops" "$REPO_ROOT/mars-ops/run.sh" --host "$OPS_HOST" --port "$OPS_PORT"
  fi
  UP_ARGS=(up --daemon --state-dir "$HOSTD_STATE_DIR")
  [[ -n "$WORKSPACE_DIR" ]] && UP_ARGS+=(--workspace-dir "$WORKSPACE_DIR")
  [[ -n "$LABEL" ]] && UP_ARGS+=(--label "$LABEL")
  start_nohup_daemon "abel-hostd" "$HOSTD_BIN" "${UP_ARGS[@]}"
fi

# 6. Automated post-deploy health checks (zero secrets printed).
echo ">>> 正在执行部署后健康体检..."
"$HOSTD_BIN" --doctor || echo "提示：abel-hostd --doctor 存在未通过项，请按上方提示检查（例如按需配置 ~/.config/abel-hostd/providers.json 0600）。"
if (( WITH_OPS == 1 )) && command -v curl >/dev/null 2>&1; then
  ops_ok=0
  for _ in $(seq 1 10); do
    if curl -sf --max-time 2 "http://127.0.0.1:${OPS_PORT}/api/v1/health" >/dev/null 2>&1; then
      ops_ok=1
      break
    fi
    sleep 1
  done
  if (( ops_ok == 1 )); then
    echo ">>> Mars Ops 健康检查通过：http://127.0.0.1:${OPS_PORT}/api/v1/health"
  else
    echo "提示：Mars Ops 暂未响应健康检查，请查看日志（journalctl --user -u mars-ops.service 或 ${HOSTD_STATE_DIR}/mars-ops.log）。"
  fi
fi

echo "=== 部署完成 ==="
echo "  状态查看：./scripts/deploy_abel_backend.sh --status --ops-port ${OPS_PORT}"
echo "  卸载清理：./scripts/deploy_abel_backend.sh --uninstall"
if (( WITH_OPS == 1 )); then
  echo "  运维控制台：http://127.0.0.1:${OPS_PORT}/"
fi

# 7. Optional immediate QR pairing so the user goes straight from one command to phone scan.
if (( DO_PAIR == 0 && PAIR_SET == 0 )) && [[ -t 0 ]]; then
  read -r -p "现在立刻生成手机扫码配对二维码？[Y/n] " ans_pair
  if [[ -z "$ans_pair" || "${ans_pair,,}" == "y" || "${ans_pair,,}" == "yes" ]]; then
    DO_PAIR=1
  fi
fi
if (( DO_PAIR == 1 )); then
  echo ">>> 启动扫码配对（手机打开 Abel → 设置 → Abel Work 电脑直连 → 扫码连接电脑）..."
  exec "$HOSTD_BIN" --pair
fi
