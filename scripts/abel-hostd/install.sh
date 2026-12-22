#!/bin/sh
# Abel Work 电脑端一键安装脚本（Linux / macOS）
# 环境变量：
#   ABEL_VERSION      版本标签或 latest（默认 latest）
#   ABEL_INSTALL_DIR  安装目录（默认 $HOME/.local/bin）
#   ABEL_REPO         GitHub 仓库（默认 eligao123/abel-work）
#   ABEL_BASE_URL     可选，设置后直接从 <ABEL_BASE_URL>/<filename> 下载并跳过 GitHub 地址拼接
set -eu

APP_NAME="abel-hostd"
DEFAULT_REPO="eligao123/abel-work"

EXIT_UNSUPPORTED=10
EXIT_VERIFY=21
EXIT_DOWNLOAD=22
EXIT_ARCHIVE=23
EXIT_INSTALL=24
EXIT_USAGE=2

TMP_DIR=""
TMP_TARGET=""

cleanup() {
    if [ -n "${TMP_TARGET:-}" ] && [ -e "$TMP_TARGET" ]; then
        rm -f -- "$TMP_TARGET" || true
    fi
    if [ -n "${TMP_DIR:-}" ] && [ -d "$TMP_DIR" ]; then
        rm -rf -- "$TMP_DIR" || true
    fi
}
trap cleanup 0 1 2 15

fail() {
    code="$1"
    shift
    printf '安装失败：%s\n' "$*" >&2
    exit "$code"
}

detect_target() {
    os_name="$(uname -s)"
    arch_name="$(uname -m)"
    case "$os_name" in
        Linux)
            case "$arch_name" in
                x86_64|amd64)
                    TARGET="x86_64-unknown-linux-gnu"
                    ;;
                aarch64|arm64)
                    TARGET="aarch64-unknown-linux-gnu"
                    ;;
                *)
                    fail "$EXIT_UNSUPPORTED" "不支持的 Linux 架构：$arch_name"
                    ;;
            esac
            ;;
        Darwin)
            case "$arch_name" in
                x86_64|amd64)
                    TARGET="x86_64-apple-darwin"
                    ;;
                aarch64|arm64)
                    TARGET="aarch64-apple-darwin"
                    ;;
                *)
                    fail "$EXIT_UNSUPPORTED" "不支持的 macOS 架构：$arch_name"
                    ;;
            esac
            ;;
        *)
            fail "$EXIT_UNSUPPORTED" "不支持的操作系统：$os_name（仅支持 Linux 与 macOS）"
            ;;
    esac
}

resolve_source() {
    version_input="${ABEL_VERSION:-latest}"
    repo_input="${ABEL_REPO:-$DEFAULT_REPO}"
    base_input="${ABEL_BASE_URL:-}"

    if [ -n "$base_input" ]; then
        BASE_URL="${base_input%/}"
        if [ "$version_input" = "latest" ]; then
            fail "$EXIT_USAGE" "使用 ABEL_BASE_URL 时请同时设置 ABEL_VERSION（例如 v0.1.0）"
        fi
        artifact_tag="$version_input"
        asset_name="${APP_NAME}-${artifact_tag}-${TARGET}.tar.gz"
        archive_url="${BASE_URL}/${asset_name}"
        sums_url="${BASE_URL}/SHA256SUMS.txt"
        return 0
    fi

    if [ "$version_input" = "latest" ]; then
        latest_url="https://github.com/${repo_input}/releases/latest"
        effective="$(curl -fsSLI -o /dev/null -w '%{url_effective}' "$latest_url" 2>/dev/null || true)"
        effective="${effective%/}"
        release_tag="${effective##*/}"
        case "$release_tag" in
            abel-hostd-v*)
                ;;
            *)
                fail "$EXIT_DOWNLOAD" "无法解析最新版本，请检查网络或显式设置 ABEL_VERSION（例如 v0.1.0）；若仓库为私有或尚未发布 Release，请从 GitHub Releases 页面手动下载压缩包与 SHA256SUMS.txt 后校验安装"
                ;;
        esac
    else
        case "$version_input" in
            abel-hostd-v*)
                release_tag="$version_input"
                ;;
            v*)
                release_tag="abel-hostd-${version_input}"
                ;;
            *)
                release_tag="abel-hostd-v${version_input}"
                ;;
        esac
    fi

    case "$release_tag" in
        abel-hostd-v*)
            ;;
        *)
            fail "$EXIT_USAGE" "无效的版本标签：$release_tag"
            ;;
    esac

    artifact_tag="${release_tag#abel-hostd-}"
    asset_name="${APP_NAME}-${artifact_tag}-${TARGET}.tar.gz"
    download_base="https://github.com/${repo_input}/releases/download/${release_tag}"
    archive_url="${download_base}/${asset_name}"
    sums_url="${download_base}/SHA256SUMS.txt"
}

download_file() {
    url="$1"
    dest="$2"
    hint="${3:-}"
    if ! curl -fsSL --retry 2 --connect-timeout 20 -o "$dest" "$url"; then
        if [ -n "$hint" ]; then
            fail "$EXIT_DOWNLOAD" "下载失败：$url（$hint）"
        fi
        fail "$EXIT_DOWNLOAD" "下载失败：$url"
    fi
}

verify_archive() {
    if [ ! -s "$archive" ]; then
        fail "$EXIT_VERIFY" "校验失败：安装包为空或不存在"
    fi
    if [ ! -s "$sums" ]; then
        fail "$EXIT_VERIFY" "校验失败：SHA256SUMS.txt 为空或不存在"
    fi

    if command -v sha256sum >/dev/null 2>&1; then
        actual="$(sha256sum "$archive" | awk '{print tolower($1)}')"
    elif command -v shasum >/dev/null 2>&1; then
        actual="$(shasum -a 256 "$archive" | awk '{print tolower($1)}')"
    else
        fail "$EXIT_VERIFY" "校验失败：未找到 sha256sum 或 shasum，无法校验安装包"
    fi

    expected="$(awk -v f="$asset_name" '
        {
            sub(/\r$/, "")
            hash=$1
            name=$0
            sub(/^[0-9A-Fa-f]+[ \t]+\*?/, "", name)
            sub(/^[ \t]+/, "", name)
            if (name == f && length(hash) == 64 && hash ~ /^[0-9A-Fa-f]+$/) {
                print tolower(hash)
                exit
            }
        }
    ' "$sums")"

    if [ -z "$expected" ]; then
        fail "$EXIT_VERIFY" "校验失败：SHA256SUMS.txt 中未找到 ${asset_name}"
    fi
    if [ "$actual" != "$expected" ]; then
        fail "$EXIT_VERIFY" "校验失败：SHA256 哈希不匹配（${asset_name}）"
    fi
}

extract_archive() {
    EXTRACT_DIR="${TMP_DIR}/extract"
    mkdir -p "$EXTRACT_DIR" || fail "$EXIT_ARCHIVE" "解压失败：无法创建临时解压目录"
    entries="$(tar -tzf "$archive" 2>/dev/null)" || fail "$EXIT_ARCHIVE" "解压失败：安装包格式无效"
    case "$entries" in
        "abel-hostd"|"./abel-hostd")
            ;;
        *)
            fail "$EXIT_ARCHIVE" "解压失败：安装包根目录内容不符合预期"
            ;;
    esac
    tar -xzf "$archive" -C "$EXTRACT_DIR" || fail "$EXIT_ARCHIVE" "解压失败：无法展开安装包"
    if [ ! -f "${EXTRACT_DIR}/abel-hostd" ]; then
        fail "$EXIT_ARCHIVE" "解压失败：未找到 abel-hostd"
    fi
}

install_binary() {
    if [ -z "${INSTALL_DIR:-}" ]; then
        fail "$EXIT_INSTALL" "未设置安装目录"
    fi
    mkdir -p "$INSTALL_DIR" || fail "$EXIT_INSTALL" "无法创建安装目录：$INSTALL_DIR"
    target="${INSTALL_DIR}/abel-hostd"
    TMP_TARGET="${INSTALL_DIR}/.abel-hostd.tmp.$$"
    cp "${EXTRACT_DIR}/abel-hostd" "$TMP_TARGET" || fail "$EXIT_INSTALL" "无法写入临时安装文件"
    chmod 0755 "$TMP_TARGET" || fail "$EXIT_INSTALL" "无法设置可执行权限"
    mv -f "$TMP_TARGET" "$target" || fail "$EXIT_INSTALL" "无法覆盖目标文件：$target"
    TMP_TARGET=""
}

main() {
    detect_target

    if [ -n "${ABEL_INSTALL_DIR:-}" ]; then
        INSTALL_DIR="$ABEL_INSTALL_DIR"
    else
        if [ -z "${HOME:-}" ]; then
            fail "$EXIT_INSTALL" "未设置 HOME，无法确定默认安装目录"
        fi
        INSTALL_DIR="${HOME}/.local/bin"
    fi

    if ! command -v curl >/dev/null 2>&1; then
        fail "$EXIT_DOWNLOAD" "未找到 curl，请先安装 curl 后重试"
    fi

    resolve_source

    TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/abel-hostd-install.XXXXXX")" || fail "$EXIT_INSTALL" "无法创建临时目录"
    archive="${TMP_DIR}/${asset_name}"
    sums="${TMP_DIR}/SHA256SUMS.txt"

    archive_hint="请确认该版本已发布当前平台的安装包，或从 GitHub Releases 页面查看可用附件并手动下载校验"
    case "$TARGET" in
        *apple-darwin*)
            archive_hint="该版本可能暂未包含 macOS 安装包；请查看 GitHub Releases 附件，或稍后重试"
            ;;
        *linux*)
            archive_hint="请确认该版本已发布当前 Linux 架构的安装包，或从 GitHub Releases 页面查看可用附件并手动下载校验"
            ;;
    esac
    download_file "$archive_url" "$archive" "$archive_hint"
    download_file "$sums_url" "$sums" "请确认该版本已发布 SHA256SUMS.txt，或从 GitHub Releases 页面手动下载校验"
    verify_archive
    extract_archive
    install_binary

    target="${INSTALL_DIR}/abel-hostd"
    case ":${PATH:-}:" in
        *":${INSTALL_DIR}:"*)
            ;;
        *)
            printf '提示：%s 不在 PATH 中，请将以下一行加入 shell 配置：export PATH="%s:$PATH"\n' "$INSTALL_DIR" "$INSTALL_DIR"
            ;;
    esac
    printf '已安装 abel-hostd 到 %s\n' "$target"
    printf '下一步：在电脑终端运行 abel-hostd up，然后用手机扫描二维码或复制配对链接完成连接。\n'
}

main "$@"
