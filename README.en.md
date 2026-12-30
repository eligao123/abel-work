# Abel Work

**English** | [中文](README.md)

Current Version: v3.6.3

**Abel Work** is a privacy-first, ready-to-use **Android autonomous AI assistant + end-to-end encrypted computer control** runtime.

No root required: on your phone, Abel uses Android Accessibility Services to autonomously order takeout, compare prices across stores, and execute multi-step screen workflows. It also supports instant camera Q&A, full-duplex real-time voice calls, in-chat model switching, offline local LLMs, and proactive watchers. At the same time, it pairs securely with your Linux PC over an `iroh` P2P end-to-end encrypted tunnel so you can dispatch `/pc` workspace jobs, stream live logs, and optionally inspect desktop windows via the read-only `DesktopEye` extension.

> **Beta Notice**: This is a public beta release. Protocols, pairing ticket formats, extension interfaces, and UI layouts may change between updates. Use it for non-critical tasks and keep backups of important data.

---

## What Abel Can Do

| Capability | What You Can Say / Do | Core Mechanism & Safeguards |
| --- | --- | --- |
| **Autonomous Phone Control (Mode 1 GUI Agent)** | "Order the cheapest iced americano on Meituan", "Open the app, filter options, and add to cart" | Rootless Accessibility driver, L1 known-path world-model acceleration, multi-turn prompt prefix caching, on-demand visual prefetch, SSE keep-alive streaming |
| **Multimodal Chat & Instant Model Switching** | Snap a photo to ask questions, analyze gallery/files, switch between `gpt` / `claude` / `deepseek` / custom compatible relays mid-conversation | One-tap switcher at the top of the `+` panel, auto-refresh model list, automatic EXIF metadata stripping on captured photos |
| **Dual-Mode Voice Interaction** | Tap the mic for quick dictation-to-text, or tap the waveform button for full-duplex real-time voice calls | Waveform call by default when input is empty, auto-switches to Send while typing; switch to typing mid-call without dropping the session |
| **Personal Assistant & Proactive Watchers** | Screen summaries, meeting notes, structured research reports, task teaching (Teach), scheduled message/price alerts | Notifies only when meaningful changes occur, Dynamic Island notifications, Memory Hub archive, large-text Care/Elder mode |
| **MA60 Market Watch** | Drag-to-reorder watchlist items, track live MA60 deviation and status | Tabular-numeral (`tnum`) vertical rolling digits, long-press drag sorting, one-tap copy with verification feedback |
| **Encrypted PC Control (`/pc`)** | `/pc run -- echo "hello"`, run scripts/builds/log checks, optional read-only desktop screenshots | `iroh` P2P encrypted tunnel (**zero cloud account, zero API key required**), QR fingerprint verification, live streaming logs |
| **Offline Mode & BYOK Privacy** | Offline chat, offline speech recognition, local knowledge retrieval | API keys stored strictly in Android Keystore; supports `Sherpa-ONNX` offline ASR and GGUF local LLMs |

### What's New in v3.6.3

- **Native Windows `DesktopEye` Read-Only Observer & High-DPI Normalization (Stage B)**
  - Added a pure-stdlib `ctypes` `win32` backend to [desktop_eye.py](extensions/desktop-eye/desktop_eye.py): Per-Monitor-V2 DPI awareness, `DwmGetWindowAttribute` physical/logical rectangle normalization, `PrintWindow` / `BitBlt` single-window capture (pure-Python PNG encoder, zero pip dependencies), and fail-closed refusal for Windows sensitive windows (UAC `consent.exe`, `CredentialUIBroker` / Windows Hello, `BitLocker`, `InPrivate`, Credential Manager) before capture begins.
  - Updated `abel-hostd`'s extension runner for native Windows `.py` execution via `python`, a minimal Windows OS env allowlist, and `taskkill /T /F` emergency-stop cleanup.
- **Native Windows Pairing & `/pc` Job Control (Stage A)**
  - Added cross-platform `cfg(unix)` / `cfg(windows)` abstractions and fail-closed guards across `abel-hostd` (`uds_ipc`, `proxy/server`, `uds_bridge`, `agent_runner`, `sandbox/readback`, and `supervisor` `taskkill` process-tree cleanup).
  - Updated public-beta CI/release workflow templates with a `windows-latest` job and `abel-hostd-windows-x86_64.zip` packaging (Windows `DesktopEye` GUI observation/control and Linux `bwrap` coding sandbox remain Stage B / Linux-only and fail closed on Windows).
- **In-Chat Live Video Render Progress Card & Raised Budgets**
  - Added a 4-stage live render progress card (`Assets → Audio → Render → Mux`, shimmer progress bar, tabular rolling percentage, and a `>= 48dp` Stop button). Video/storyboard follow-ups (e.g., "OK looks good", "continue generating the video") now stay in the chat pipeline instead of switching to Workstation mode.
  - Raised per-task token budget tiers to `500k / 2M (default) / 20M (unlimited)`, per-task steps to `128`, daily limits to `50M tokens / 1024 steps`, and Workstation default rounds to `40`.
- **Copy Conversation ID & Cross-Session Context Inheritance**
  - Added an **Inherit by ID** button in the drawer alongside the active session's short ID hint. Long-press any session to **Copy Conversation ID** or **Inherit into New Chat**.
  - Fixed a bug where phone-number redaction corrupted structural `runId` values containing 8+ consecutive digits, leaving "Keep changes" unresponsive; confirmation and rollback now also accept legacy redacted IDs.
- **Full v2 UI/UX Redesign & Eye-Care Visual System**
  - New **Liquid Glass "A"** adaptive icon (symmetric architectural pillars with a warm amber core, plus Android 13+ Material You monochrome layer).
  - **Inkstone Dark / Rice-Paper Light** eye-care themes with zero pure black/white, MD3 `4dp / 8dp` spacing grid, `>= 48×48dp` touch targets, and adaptive S24 portrait / DeX split-screen breakpoints.
  - **Liquid Glass translucent surfaces** (native on Android 12+, automatic solid fallback on older versions) and **8 native motion primitives** (precision Bézier easing, spring layout reflow, tabular rolling numbers, drag-and-drop sorting, 3-state buttons, reveal titles, and shimmer progress bars), plus a one-tap **Performance Degraded Mode (zero blur, zero springs, battery saver)**.
  - Preserves the **3D particle planet home screen** (ambient sheen placed behind the horizon so the planet and rings stay fully unobstructed) and the original immersive voice UI.
- **Quick Model Switcher in the `+` Panel**
  - Tap **`+`** on the left of the composer bar to view the active provider and model. Tap it to open the **Switch Chat Model** dialog for one-tap switching, auto/manual model list refresh, provider switching, or custom model ID entry—without leaving the conversation.
- **Unified Model Configuration & Connection Check**
  - Settings → Cloud Models & Credentials now includes 3-state **Save & Test Connection** and **Test & Fetch Models** buttons with inline status dots and feedback right next to your credentials.

---

## Security Architecture & Hard Boundaries

Abel separates "autonomous execution" from "strict authority limits" with two hard layers:

- **Fail-Closed Safety Kernel (`:core-kernel` / `:core-spi`)**: Deterministic Gate 1 filters risky actions and redacts sensitive fields. High-risk or financial actions must pass **Gate 2 human approval**; rejection or timeout fails closed.
- **Payments & High-Risk Actions Always Require Confirmation**: For order submission, payment, or irreversible system changes, Abel stops at the confirmation screen and waits for your explicit authorization—never submitting or paying silently.
- **Global Emergency Stop**: One-tap kill switch freezes execution channels and interrupts active tasks during text runs, cross-app control, and real-time voice calls.
- **Data Minimization**: Camera captures automatically strip EXIF metadata and clean up temporary files. Before taking any screenshot, `DesktopEye` inspects the active window and fails closed with title redaction if it detects a password manager, private/incognito browser, authentication prompt, or unlock dialog.

---

## Support Matrix

| Component | Supported Platform / Arch | Notes |
| --- | --- | --- |
| **Abel Work Beta APK (`work.abel.beta`)** | Android 12+ (API 31+), `arm64-v8a` | Can coexist alongside the standard build |
| **`abel-hostd` Host Daemon** | Linux `x86_64` / Windows `x86_64` (Native Beta) | Full features on Linux; pairing, `/pc` jobs, and streaming logs on Windows (`bwrap` coding sandbox is Linux-only) |
| **`DesktopEye` Extension (Optional)** | Linux `x86_64` / Windows `x86_64` (Read-Only Beta) | Read-only active window summary & high-DPI normalized single-window capture with sensitive-window fail-closed filtering; runs in `mock` mode on WSL2 |

macOS hosts, Windows keyboard/mouse input injection, Android x86 emulators, and 32-bit devices are not yet supported. On WSL2, `/pc` jobs and streaming logs work normally while `DesktopEye` falls back to `mock` output without reading your real desktop.

---

## 3-Minute Quickstart

### Scenario A: Standalone Android Use (AI Chat + Phone Control)

1. Download and install `abel-work-v3.6.3-arm64.apk` from the **Releases** page (allow "Install unknown apps").
2. Open the app and go to **Settings → Connection Status Bar (Models & Orchestration)** (or tap **`+`** in chat → top model bar). Enter your OpenAI-compatible HTTPS Base URL and API Key, then tap **Save & Test Connection**.
3. Once connected, select your primary model directly (or switch anytime from the chat `+` panel).
4. Enable the **Abel Accessibility Service** when prompted on the home screen to start chatting, snapping photos, making real-time voice calls, or delegating phone workflows.

### Scenario B: Paired Linux / Windows Computer Control

#### 1. Download & Verify

Download these files from the **Releases** page into the same directory:

- Linux host: `abel-hostd-linux-x86_64.tar.gz` — or Windows host: `abel-hostd-windows-x86_64.zip`
- `abel-work-v3.6.3-arm64.apk`
- `desktop-eye-v0.1.0.tar.gz` (optional, Linux desktop observation only)
- `SHA256SUMS.txt`

Extract and verify checksums (Linux):

```bash
tar -xzf abel-hostd-linux-x86_64.tar.gz
chmod +x abel-hostd

# Verify downloaded files:
sha256sum -c --ignore-missing SHA256SUMS.txt
```

Windows PowerShell extract & verify:

```powershell
Expand-Archive abel-hostd-windows-x86_64.zip -DestinationPath . -Force
Get-FileHash .\abel-hostd-windows-x86_64.zip -Algorithm SHA256
# Confirm the hash matches SHA256SUMS.txt before running
```

Every checksum must match / print `OK`. If any check fails, re-download the file and do not install it.

#### 2. Pair via Terminal QR & Run Your First Job

```bash
# Linux
./abel-hostd up
```

```powershell
# Windows (PowerShell)
.\abel-hostd.exe up
```

The terminal displays a QR code, a one-line `abel://p1/...` pairing link, and the host fingerprint. Scan the QR code (or paste the link) in **Abel Work Beta**, verify the fingerprints match on both screens, and confirm pairing.

Once paired, send this from your phone:

```text
/pc run -- echo "hello from abel"
```

The task card streams live output; brief network drops automatically backfill missing log segments. To pair another device later, run `./abel-hostd --pair` for a new single-use pairing ticket.

---

## Repository Structure

| Directory | Description |
| --- | --- |
| `mobile-agent-v2/` | Android app (Kotlin, native Views, `:core-spi` / `:core-kernel` safety kernel, and `:app`) |
| `abel-hostd/` | Linux host daemon (Rust, `iroh` transport, job runner, extension manager, and sandbox) |
| `abel-tunnel-jni/` | Rust JNI bridge for the encrypted Android ↔ `abel-hostd` tunnel |
| `abel-embed-jni/` | Rust JNI bridge for on-device vector embeddings |
| `abel-llm-jni/` | Rust JNI bridge for on-device offline LLMs (GGUF) |
| `extensions/desktop-eye/` | Optional read-only desktop observation extension (Python) |
| `extensions/local-rag/` | Optional local RAG knowledge retrieval extension (Python) |
| `catalog/` | On-device model and resource manifests |

---

## Local Development & Build

The binary dependency `sherpa-onnx-2.0.3.aar` is not committed to Git. Before building Android locally, run from the repository root (SHA-256 verified automatically):

```bash
bash scripts/fetch_sherpa_onnx.sh
```

Requirements: **JDK 17**, Android SDK (API 35+), Rust stable (with `aarch64-linux-android` target), and Python 3.

```bash
# Android offline unit tests (example)
cd mobile-agent-v2
./gradlew :app:testPublicBetaDebugUnitTest :core-kernel:test :core-spi:test --offline

# Host daemon & JNI offline checks
cargo check --offline --manifest-path abel-hostd/Cargo.toml --features iroh-transport,llm-proxy,agent-sandbox
cargo check --offline --manifest-path abel-tunnel-jni/Cargo.toml
cargo test  --offline --manifest-path abel-embed-jni/Cargo.toml
```

---

## DesktopEye Read-Only Observation (Optional)

`DesktopEye` only reads the active window summary or a single window screenshot—**it never injects keyboard/mouse input or alters desktop state**.

1. Extract `desktop-eye-v0.1.0.tar.gz` to get `desktop-eye/` (containing `extension.json` and `desktop_eye.py`).
2. Follow the host extension workflow: `ext.stage` → `ext.verify` → `ext.promote`. Both `stage` and `promote` require reviewing a summary on your phone and approving a single-use `preview_token`; expired or replayed tokens fail closed.
3. Open the **DesktopEye** panel, pick **Window Summary** or **Single-Window Capture**, and confirm the single-use preview token to execute.

**Privacy Refusal Rules**: Before running any screenshot command or Win32 capture call, the extension checks the active window's app name, class name, and title. Password managers, private/incognito browsers, authentication prompts, and unlock dialogs (including Linux `pinentry`/`polkit` and Windows UAC `consent.exe`, Windows Hello, `BitLocker`, and `InPrivate`) trigger an immediate fail-closed refusal with the title replaced by `[REDACTED_SENSITIVE_WINDOW]`. Never confirm captures of windows containing passwords, OTP codes, private chats, or financial data.

---

## Uninstall & Cleanup

1. Stop active jobs on Linux / Windows and run uninstall:

```bash
# Linux: remove user-level service, binary, data, and cache
./abel-hostd --uninstall

# Also remove configuration and pairing data
./abel-hostd --uninstall --purge-config
```

```powershell
# Windows (PowerShell)
.\abel-hostd.exe --uninstall
.\abel-hostd.exe --uninstall --purge-config
```

2. Optionally verify no leftover directories remain:

```bash
ls -ld ~/.local/bin/abel-hostd \
  ~/.config/abel-hostd \
  ~/.local/share/abel-hostd \
  ~/.cache/abel-hostd \
  ~/.config/systemd/user/abel-hostd.service
```

3. Revoke other paired devices: run `./abel-hostd --peers` to list peers, then `./abel-hostd --revoke <peer_id>` or `./abel-hostd --revoke --all`.
4. On Android, uninstall **Abel Work Beta** (`work.abel.beta`) from **Settings → Apps**.

---

## BYOK, Privacy & Security

- **Zero API Key for Direct PC Jobs**: `/pc` workspace jobs and live logs use the P2P end-to-end encrypted tunnel—no cloud account or LLM API key required.
- **Bring Your Own Key (BYOK) for AI Chat**: AI chat, model selection, and autonomous phone control use the API key you configure locally, stored encrypted on-device and never bundled in source or public releases.
- **Protect Your Credentials**: Always verify fingerprints during first pairing. Never post pairing links, `pair_token`, API keys, or sensitive screenshots in public issues or chats.
- **Reporting Vulnerabilities**: Please report security issues privately following [SECURITY.md](SECURITY.md).
- **License**: See [LICENSE](LICENSE).
