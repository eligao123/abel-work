#!/usr/bin/env python3
"""Read-only Linux and Windows desktop observer extension for Abel Work (DesktopEye).

The extension is intentionally standard-library only. It never simulates input,
never writes to its package directory, and fails closed on sensitive windows
before any screenshot command or Win32 capture call is started.
"""

import ast
import base64
import hashlib
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import zlib

MAX_RAW_IMAGE_BYTES = 42 * 1024
MAX_STDOUT_BYTES = 64 * 1024
ADAPTIVE_SCALES = (0.75, 0.5, 0.35, 0.25)
ADAPTIVE_PALETTE_COLORS = (256, 128, 64)
REDACTED_TITLE = "[REDACTED_SENSITIVE_WINDOW]"
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
DESKTOP_ENV_ALLOWLIST = (
    "DISPLAY",
    "WAYLAND_DISPLAY",
    "XDG_RUNTIME_DIR",
    "DBUS_SESSION_BUS_ADDRESS",
    "XAUTHORITY",
)
SUBPROCESS_TIMEOUT_SEC = 3.0

SENSITIVE_RULES = (
    (
        "password_manager",
        (
            "keepass",
            "keepassxc",
            "1password",
            "bitwarden",
            "enpass",
            "lastpass",
            "dashlane",
            "proton pass",
            "gnome-keyring",
            "seahorse",
            "credential manager",
            "roboform",
            "nordpass",
            "keeper",
        ),
    ),
    (
        "private_browsing",
        (
            "incognito",
            "inprivate",
            "private browsing",
            "无痕",
            "隐私浏览",
            "tor browser",
        ),
    ),
    (
        "auth_dialog",
        (
            "pinentry",
            "polkit",
            "gcr-prompter",
            "ssh-askpass",
            "kwallet",
            "authentication required",
            "unlock keyring",
            "passphrase",
            "recovery phrase",
            "seed phrase",
            "user account control",
            "用户帐户控制",
            "consent.exe",
            "credentialuibroker",
            "windows hello",
            "lockapp",
            "bitlocker",
            "windows 安全中心",
            "windows security",
        ),
    ),
)

MOCK_SCENES = {
    "normal": {
        "app_name": "Mozilla Firefox",
        "app_class": "firefox",
        "title": "Example Domain - Mozilla Firefox",
    },
    "password_manager": {
        "app_name": "KeePassXC",
        "app_class": "keepassxc",
        "title": "Passwords - KeePassXC",
    },
    "incognito": {
        "app_name": "Mozilla Firefox",
        "app_class": "firefox",
        "title": "Private Browsing - Mozilla Firefox",
    },
    "pinentry": {
        "app_name": "pinentry-gtk-2",
        "app_class": "pinentry",
        "title": "Please enter the passphrase",
    },
    "oversize": {
        "app_name": "Terminal",
        "app_class": "org.gnome.Terminal",
        "title": "Oversize Capture Fixture",
    },
}


def classify_sensitive_window(app_name, app_class, window_title):
    """Return a sensitive category when any visible window field matches."""
    haystack = "\n".join(
        str(value or "") for value in (app_name, app_class, window_title)
    ).lower()
    for category, needles in SENSITIVE_RULES:
        for needle in needles:
            if needle in haystack:
                return category
    return None


def _env_present(name):
    return bool(os.environ.get(name))


def _env_probe():
    return {
        "allowlisted_present": {
            name: _env_present(name) for name in DESKTOP_ENV_ALLOWLIST
        },
        "non_allowlisted_absent": {
            "SECRET_TOKEN": not _env_present("SECRET_TOKEN"),
        },
    }


def _attach_env_probe(payload, include_env_probe):
    if include_env_probe is True:
        payload["env_probe"] = _env_probe()
    return payload


def _error_response(error_code, message, **extra):
    payload = {"status": "error", "error_code": error_code, "message": message}
    payload.update(extra)
    return payload


def _capture_too_large(actual_raw_bytes, include_env_probe):
    payload = {
        "status": "error",
        "mode": "capture",
        "error_code": "CAPTURE_TOO_LARGE",
        "max_raw_bytes": MAX_RAW_IMAGE_BYTES,
        "actual_raw_bytes": int(actual_raw_bytes),
        "message": "capture exceeds the E1 stdout-safe raw image budget",
    }
    return _attach_env_probe(payload, include_env_probe)


def _summary_success(backend, window, category, include_env_probe):
    sensitive = category is not None
    active_window = {
        "app_name": window["app_name"],
        "app_class": window["app_class"],
        "title": REDACTED_TITLE if sensitive else window["title"],
        "sensitive": sensitive,
        "capture_allowed": not sensitive,
        "redacted_reason": category,
    }
    if category is None and isinstance(window.get("geometry"), dict):
        active_window["geometry"] = window["geometry"]
    payload = {
        "status": "ok",
        "mode": "summary",
        "backend": backend,
        "active_window": active_window,
        "window_count": 1,
        "sensitive_window_count": 1 if sensitive else 0,
    }
    return _attach_env_probe(payload, include_env_probe)


def _denied_capture(window, category, include_env_probe):
    payload = {
        "status": "denied",
        "mode": "capture",
        "error_code": "SENSITIVE_WINDOW_DENIED",
        "denied_reason": category,
        "capture_allowed": False,
        "window": {
            "app_name": window["app_name"],
            "app_class": window["app_class"],
            "title": REDACTED_TITLE,
            "sensitive": True,
        },
    }
    return _attach_env_probe(payload, include_env_probe)


def _png_chunk(chunk_type, data):
    crc = zlib.crc32(chunk_type + data) & 0xFFFFFFFF
    return (
        struct.pack(">I", len(data))
        + chunk_type
        + data
        + struct.pack(">I", crc)
    )


def _build_mock_png(width=16, height=16):
    rows = bytearray()
    for y in range(height):
        rows.append(0)
        for x in range(width):
            rows.extend(((x * 17) & 0xFF, (y * 17) & 0xFF, 0x80))
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        PNG_SIGNATURE
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", zlib.compress(bytes(rows), 9))
        + _png_chunk(b"IEND", b"")
    )


def _png_dimensions(raw):
    if len(raw) < 24 or not raw.startswith(PNG_SIGNATURE):
        return None
    if raw[12:16] != b"IHDR":
        return None
    width, height = struct.unpack(">II", raw[16:24])
    return width, height


def _load_pillow():
    try:
        from PIL import Image
        return Image
    except Exception:
        return None


def _encode_png(image):
    buffer = io.BytesIO()
    image.save(buffer, format="PNG", optimize=True, compress_level=9)
    return buffer.getvalue()


def _encode_png_within_budget(raw_image):
    if len(raw_image) <= MAX_RAW_IMAGE_BYTES:
        return raw_image
    Image = _load_pillow()
    if Image is None:
        return None
    try:
        with Image.open(io.BytesIO(raw_image)) as source:
            source.load()
            width, height = source.size
            base = source.convert("RGB")
    except Exception:
        return None
    if width < 1 or height < 1:
        return None
    resample = getattr(getattr(Image, "Resampling", Image), "LANCZOS", 1)
    quantize = getattr(getattr(Image, "Quantize", Image), "MEDIANCUT", 0)
    dither = getattr(getattr(Image, "Dither", Image), "NONE", 0)
    scaled = base
    for scale in ADAPTIVE_SCALES:
        target = (
            max(1, int(round(width * scale))),
            max(1, int(round(height * scale))),
        )
        scaled = base if target == (width, height) else base.resize(target, resample)
        try:
            candidate = _encode_png(scaled)
        except Exception:
            return None
        if len(candidate) <= MAX_RAW_IMAGE_BYTES:
            return candidate
    for colors in ADAPTIVE_PALETTE_COLORS:
        try:
            quantized = scaled.quantize(colors=colors, method=quantize, dither=dither)
            candidate = _encode_png(quantized)
        except Exception:
            return None
        if len(candidate) <= MAX_RAW_IMAGE_BYTES:
            return candidate
    return None


def _capture_success(backend, window, raw_image, include_env_probe):
    if len(raw_image) > MAX_RAW_IMAGE_BYTES:
        original_len = len(raw_image)
        raw_image = _encode_png_within_budget(raw_image)
        if raw_image is None or len(raw_image) > MAX_RAW_IMAGE_BYTES:
            return _capture_too_large(original_len, include_env_probe)
    dimensions = _png_dimensions(raw_image)
    if dimensions is None:
        return _attach_env_probe(
            _error_response(
                "CAPTURE_FAILED",
                "capture output is not a valid PNG image",
                mode="capture",
            ),
            include_env_probe,
        )
    width, height = dimensions
    window_info = {
        "app_name": window["app_name"],
        "app_class": window["app_class"],
        "title": window["title"],
        "sensitive": False,
    }
    if isinstance(window.get("geometry"), dict):
        window_info["geometry"] = window["geometry"]
    payload = {
        "status": "ok",
        "mode": "capture",
        "backend": backend,
        "window": window_info,
        "mime_type": "image/png",
        "width": width,
        "height": height,
        "byte_len": len(raw_image),
        "sha256": hashlib.sha256(raw_image).hexdigest(),
        "image_base64": base64.b64encode(raw_image).decode("ascii"),
    }
    _attach_env_probe(payload, include_env_probe)
    encoded = json.dumps(
        payload, ensure_ascii=False, separators=(",", ":")
    ).encode("utf-8")
    if len(encoded) >= MAX_STDOUT_BYTES:
        return _capture_too_large(len(raw_image), include_env_probe)
    return payload


def _unavailable(mode, message, detected_session, include_env_probe):
    payload = {
        "status": "unavailable",
        "mode": mode,
        "error_code": "DESKTOP_BACKEND_UNAVAILABLE",
        "message": message,
        "detected_session": detected_session,
    }
    return _attach_env_probe(payload, include_env_probe)


def _detected_session():
    if sys.platform == "win32":
        return "win32"
    if _env_present("WAYLAND_DISPLAY"):
        return "wayland"
    if _env_present("DISPLAY"):
        return "x11"
    return "none"


def _missing_tools(tools):
    return [tool for tool in tools if shutil.which(tool) is None]


def _run_readonly(argv, timeout=SUBPROCESS_TIMEOUT_SEC):
    try:
        return subprocess.run(
            argv,
            shell=False,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=min(float(timeout), SUBPROCESS_TIMEOUT_SEC),
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None


def _decode_quoted_values(raw):
    literals = re.findall(r'"(?:\\.|[^"\\])*"', raw or "")
    values = []
    for literal in literals:
        try:
            decoded = ast.literal_eval(literal)
        except (SyntaxError, ValueError):
            decoded = literal.strip('"')
        values.append(str(decoded))
    return values


def _x11_active_window():
    if not _env_present("DISPLAY"):
        return None, None, "DISPLAY is not set"
    missing = _missing_tools(("xdotool", "xprop"))
    if missing:
        return (
            None,
            None,
            "missing required read-only X11 CLI tools: " + ", ".join(missing),
        )
    proc = _run_readonly(["xdotool", "getactivewindow"])
    if proc is None or proc.returncode != 0:
        return None, None, "unable to read the active X11 window"
    raw_id = proc.stdout.decode("utf-8", "replace").strip()
    if not re.fullmatch(r"(?:0x[0-9a-fA-F]+|[0-9]+)", raw_id):
        return None, None, "active X11 window id is invalid"
    number = int(raw_id, 16) if raw_id.lower().startswith("0x") else int(raw_id, 10)
    window_id = "0x%x" % number
    proc = _run_readonly(
        [
            "xprop",
            "-id",
            window_id,
            "_NET_WM_NAME",
            "WM_NAME",
            "WM_CLASS",
            "_NET_WM_PID",
        ]
    )
    if proc is None or proc.returncode != 0:
        return None, None, "xprop failed to read active window metadata"
    props = {}
    for line in proc.stdout.decode("utf-8", "replace").splitlines():
        if " = " not in line:
            continue
        key, value = line.split(" = ", 1)
        prop_name = key.split("(", 1)[0].strip()
        props[prop_name] = value.strip()
    title_values = _decode_quoted_values(props.get("_NET_WM_NAME", "")) or _decode_quoted_values(
        props.get("WM_NAME", "")
    )
    title = title_values[0] if title_values else ""
    class_values = _decode_quoted_values(props.get("WM_CLASS", ""))
    app_name = class_values[0] if class_values else "unknown"
    app_class = class_values[1] if len(class_values) > 1 else app_name
    window = {
        "app_name": app_name or "unknown",
        "app_class": app_class or app_name or "unknown",
        "title": title or "[Untitled]",
    }
    return window, window_id, None


def _x11_capture_png(window_id):
    if shutil.which("import"):
        proc = _run_readonly(["import", "-window", window_id, "png:-"])
    elif shutil.which("maim"):
        proc = _run_readonly(["maim", "--window", window_id, "-"])
    else:
        return None, "missing read-only X11 capture CLI: import or maim"
    if proc is None or proc.returncode != 0 or not proc.stdout:
        return None, "read-only X11 capture command did not return PNG data"
    return proc.stdout, None


def _find_focused_sway_node(node):
    if not isinstance(node, dict):
        return None
    if node.get("focused") is True:
        return node
    for key in ("nodes", "floating_nodes"):
        for child in node.get(key, []) or []:
            found = _find_focused_sway_node(child)
            if found is not None:
                return found
    return None


def _wayland_active_window():
    if not _env_present("WAYLAND_DISPLAY"):
        return None, "WAYLAND_DISPLAY is not set"
    if shutil.which("hyprctl"):
        proc = _run_readonly(["hyprctl", "-j", "activewindow"])
        if proc is not None and proc.returncode == 0:
            try:
                data = json.loads(proc.stdout.decode("utf-8", "replace"))
            except ValueError:
                data = None
            if isinstance(data, dict) and (data.get("title") or data.get("class")):
                app_class = str(data.get("class") or data.get("initialClass") or "unknown")
                app_name = str(data.get("initialClass") or data.get("class") or "unknown")
                title = str(data.get("title") or "[Untitled]")
                return {
                    "app_name": app_name,
                    "app_class": app_class,
                    "title": title,
                }, None
    if shutil.which("swaymsg"):
        proc = _run_readonly(["swaymsg", "-t", "get_tree", "-r"])
        if proc is not None and proc.returncode == 0:
            try:
                tree = json.loads(proc.stdout.decode("utf-8", "replace"))
            except ValueError:
                tree = None
            node = _find_focused_sway_node(tree)
            if node is not None:
                props = node.get("window_properties") or {}
                app_class = str(node.get("app_id") or props.get("class") or "unknown")
                app_name = str(props.get("instance") or app_class)
                title = str(node.get("name") or "[Untitled]")
                return {
                    "app_name": app_name,
                    "app_class": app_class,
                    "title": title,
                }, None
    return None, "missing or unusable read-only Wayland tool: hyprctl or swaymsg"


def _wayland_capture_png():
    if not shutil.which("grim"):
        return None, "missing read-only Wayland capture CLI: grim"
    proc = _run_readonly(["grim", "-"])
    if proc is None or proc.returncode != 0 or not proc.stdout:
        return None, "read-only Wayland capture command did not return PNG data"
    return proc.stdout, None


def _normalize_dpi_rect(left, top, right, bottom, dpi=96):
    """Normalize a physical Win32 window rectangle into logical coordinates."""
    try:
        l_px = int(left)
        t_px = int(top)
        r_px = int(right)
        b_px = int(bottom)
    except (TypeError, ValueError):
        return None
    width_px = r_px - l_px
    height_px = b_px - t_px
    if width_px <= 0 or height_px <= 0:
        return None
    try:
        dpi_val = int(dpi)
    except (TypeError, ValueError):
        dpi_val = 96
    if dpi_val < 48 or dpi_val > 768:
        dpi_val = 96
    scale = round(dpi_val / 96.0, 4)
    return {
        "physical_rect": {
            "left": l_px,
            "top": t_px,
            "right": r_px,
            "bottom": b_px,
            "width": width_px,
            "height": height_px,
        },
        "logical_rect": {
            "left": int(round(l_px / scale)),
            "top": int(round(t_px / scale)),
            "right": int(round(r_px / scale)),
            "bottom": int(round(b_px / scale)),
            "width": max(1, int(round(width_px / scale))),
            "height": max(1, int(round(height_px / scale))),
        },
        "dpi": dpi_val,
        "dpi_scale": scale,
    }


def _encode_rgb_png(width, height, rgb_bytes):
    """Encode top-down 24-bit RGB scanlines as a valid PNG with stdlib only."""
    w = int(width)
    h = int(height)
    stride = w * 3
    if w <= 0 or h <= 0 or len(rgb_bytes) != stride * h:
        return None
    rows = bytearray()
    for y in range(h):
        rows.append(0)
        start = y * stride
        rows.extend(rgb_bytes[start : start + stride])
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    return (
        PNG_SIGNATURE
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", zlib.compress(bytes(rows), 6))
        + _png_chunk(b"IEND", b"")
    )


def _enable_win32_dpi_awareness(user32):
    # DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
    try:
        import ctypes

        fn = getattr(user32, "SetProcessDpiAwarenessContext", None)
        if fn is not None:
            fn.argtypes = [ctypes.c_void_p]
            fn.restype = ctypes.c_bool
            if fn(ctypes.c_void_p(-4)):
                return
    except Exception:
        pass
    try:
        user32.SetProcessDPIAware()
    except Exception:
        pass


def _win32_active_window():
    if sys.platform != "win32":
        return None, None, "win32 backend requires Windows"
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    _enable_win32_dpi_awareness(user32)

    hwnd = user32.GetForegroundWindow()
    if not hwnd:
        return None, None, "no foreground Win32 window is active"

    title_buf = ctypes.create_unicode_buffer(1024)
    user32.GetWindowTextW(hwnd, title_buf, len(title_buf))
    title = title_buf.value.strip()

    class_buf = ctypes.create_unicode_buffer(256)
    user32.GetClassNameW(hwnd, class_buf, len(class_buf))
    app_class = class_buf.value.strip() or "unknown"

    app_name = app_class
    pid = wintypes.DWORD(0)
    user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    if pid.value:
        # PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        handle = kernel32.OpenProcess(0x1000, False, pid.value)
        if handle:
            try:
                path_buf = ctypes.create_unicode_buffer(1024)
                size = wintypes.DWORD(len(path_buf))
                if kernel32.QueryFullProcessImageNameW(
                    handle, 0, path_buf, ctypes.byref(size)
                ):
                    exe = os.path.basename(path_buf.value.strip())
                    if exe:
                        app_name = exe
            finally:
                kernel32.CloseHandle(handle)

    rect = wintypes.RECT()
    got_rect = False
    try:
        dwmapi = ctypes.windll.dwmapi
        # DWMWA_EXTENDED_FRAME_BOUNDS = 9
        hr = dwmapi.DwmGetWindowAttribute(
            hwnd, 9, ctypes.byref(rect), ctypes.sizeof(rect)
        )
        got_rect = hr == 0
    except Exception:
        got_rect = False
    if not got_rect:
        got_rect = bool(user32.GetWindowRect(hwnd, ctypes.byref(rect)))

    dpi = 96
    try:
        fn = getattr(user32, "GetDpiForWindow", None)
        if fn is not None:
            detected_dpi = int(fn(hwnd))
            if detected_dpi > 0:
                dpi = detected_dpi
    except Exception:
        dpi = 96

    window = {
        "app_name": app_name,
        "app_class": app_class,
        "title": title or "[Untitled]",
    }
    if got_rect:
        geometry = _normalize_dpi_rect(
            rect.left, rect.top, rect.right, rect.bottom, dpi
        )
        if geometry is not None:
            window["geometry"] = geometry
    return window, hwnd, None


def _win32_capture_png(hwnd, geometry=None):
    if sys.platform != "win32":
        return None, "win32 capture requires Windows"
    if not hwnd:
        return None, "missing Win32 window handle"
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32
    gdi32 = ctypes.windll.gdi32
    _enable_win32_dpi_awareness(user32)

    if isinstance(geometry, dict) and isinstance(geometry.get("physical_rect"), dict):
        phys = geometry["physical_rect"]
        width = int(phys.get("width") or 0)
        height = int(phys.get("height") or 0)
    else:
        rect = wintypes.RECT()
        if not user32.GetWindowRect(hwnd, ctypes.byref(rect)):
            return None, "GetWindowRect failed for active Win32 window"
        width = int(rect.right - rect.left)
        height = int(rect.bottom - rect.top)
    if width <= 0 or height <= 0:
        return None, "active Win32 window has empty bounds"

    class BITMAPINFOHEADER(ctypes.Structure):
        _fields_ = [
            ("biSize", wintypes.DWORD),
            ("biWidth", ctypes.c_long),
            ("biHeight", ctypes.c_long),
            ("biPlanes", wintypes.WORD),
            ("biBitCount", wintypes.WORD),
            ("biCompression", wintypes.DWORD),
            ("biSizeImage", wintypes.DWORD),
            ("biXPelsPerMeter", ctypes.c_long),
            ("biYPelsPerMeter", ctypes.c_long),
            ("biClrUsed", wintypes.DWORD),
            ("biClrImportant", wintypes.DWORD),
        ]

    class BITMAPINFO(ctypes.Structure):
        _fields_ = [("bmiHeader", BITMAPINFOHEADER), ("bmiColors", wintypes.DWORD * 3)]

    wnd_dc = user32.GetDC(hwnd)
    if not wnd_dc:
        return None, "GetDC failed for active Win32 window"
    mem_dc = None
    bitmap = None
    old_obj = None
    try:
        mem_dc = gdi32.CreateCompatibleDC(wnd_dc)
        if not mem_dc:
            return None, "CreateCompatibleDC failed"
        bitmap = gdi32.CreateCompatibleBitmap(wnd_dc, width, height)
        if not bitmap:
            return None, "CreateCompatibleBitmap failed"
        old_obj = gdi32.SelectObject(mem_dc, bitmap)
        # PW_RENDERFULLCONTENT = 2; SRCCOPY = 0x00CC0020
        ok = bool(user32.PrintWindow(hwnd, mem_dc, 2))
        if not ok:
            ok = bool(gdi32.BitBlt(mem_dc, 0, 0, width, height, wnd_dc, 0, 0, 0x00CC0020))
        if not ok:
            return None, "PrintWindow and BitBlt failed for active Win32 window"

        row_stride = ((width * 3 + 3) // 4) * 4
        buf_size = row_stride * height
        bmi = BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = width
        bmi.bmiHeader.biHeight = -height  # top-down DIB
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 24
        bmi.bmiHeader.biCompression = 0  # BI_RGB
        bmi.bmiHeader.biSizeImage = buf_size

        dib_buf = ctypes.create_string_buffer(buf_size)
        # DIB_RGB_COLORS = 0
        lines = gdi32.GetDIBits(mem_dc, bitmap, 0, height, dib_buf, ctypes.byref(bmi), 0)
        if lines != height:
            return None, "GetDIBits returned incomplete frame"

        raw_bgr = dib_buf.raw
        rgb = bytearray(width * height * 3)
        dst = 0
        for y in range(height):
            row = raw_bgr[y * row_stride : y * row_stride + width * 3]
            rgb[dst : dst + width * 3 : 3] = row[2::3]
            rgb[dst + 1 : dst + width * 3 : 3] = row[1::3]
            rgb[dst + 2 : dst + width * 3 : 3] = row[0::3]
            dst += width * 3
        png_bytes = _encode_rgb_png(width, height, bytes(rgb))
        if png_bytes is None:
            return None, "failed to encode captured Win32 frame as PNG"
        return png_bytes, None
    finally:
        if old_obj and mem_dc:
            gdi32.SelectObject(mem_dc, old_obj)
        if bitmap:
            gdi32.DeleteObject(bitmap)
        if mem_dc:
            gdi32.DeleteDC(mem_dc)
        user32.ReleaseDC(hwnd, wnd_dc)


def _handle_request(data):
    mode = data.get("mode", "summary")
    if mode not in ("summary", "capture"):
        return _error_response(
            "INVALID_MODE", "mode must be 'summary' or 'capture'"
        )
    backend = data.get("backend", "auto")
    if backend not in ("auto", "mock", "x11", "wayland", "win32"):
        return _error_response(
            "INVALID_BACKEND",
            "backend must be 'auto', 'mock', 'x11', 'wayland', or 'win32'",
        )
    include_env_probe = data.get("include_env_probe", False) is True
    mock_scene = data.get("mock_scene", "normal")
    if backend == "mock":
        if not isinstance(mock_scene, str) or mock_scene not in MOCK_SCENES:
            return _error_response(
                "INVALID_SCENE",
                "mock_scene must be normal, password_manager, incognito, pinentry, or oversize",
            )
        window = MOCK_SCENES[mock_scene]
        category = classify_sensitive_window(
            window["app_name"], window["app_class"], window["title"]
        )
        if mode == "summary":
            return _summary_success("mock", window, category, include_env_probe)
        if category is not None:
            return _denied_capture(window, category, include_env_probe)
        if mock_scene == "oversize":
            return _capture_too_large(
                MAX_RAW_IMAGE_BYTES + 4096, include_env_probe
            )
        raw_image = _build_mock_png(16, 16)
        return _capture_success("mock", window, raw_image, include_env_probe)

    detected = _detected_session()
    resolved = detected if backend == "auto" else backend
    if resolved == "none":
        return _unavailable(
            mode,
            "no Wayland or X11 desktop session was detected",
            detected,
            include_env_probe,
        )
    if resolved == "x11":
        window, window_id, error = _x11_active_window()
        if error is not None:
            return _unavailable(mode, error, detected, include_env_probe)
        category = classify_sensitive_window(
            window["app_name"], window["app_class"], window["title"]
        )
        if mode == "summary":
            return _summary_success("x11", window, category, include_env_probe)
        if category is not None:
            return _denied_capture(window, category, include_env_probe)
        raw_image, error = _x11_capture_png(window_id)
        if error is not None:
            return _unavailable(mode, error, detected, include_env_probe)
        return _capture_success("x11", window, raw_image, include_env_probe)

    if resolved == "wayland":
        window, error = _wayland_active_window()
        if error is not None:
            return _unavailable(mode, error, detected, include_env_probe)
        category = classify_sensitive_window(
            window["app_name"], window["app_class"], window["title"]
        )
        if mode == "summary":
            return _summary_success("wayland", window, category, include_env_probe)
        if category is not None:
            return _denied_capture(window, category, include_env_probe)
        raw_image, error = _wayland_capture_png()
        if error is not None:
            return _unavailable(mode, error, detected, include_env_probe)
        return _capture_success("wayland", window, raw_image, include_env_probe)

    if resolved == "win32":
        window, hwnd, error = _win32_active_window()
        if error is not None:
            return _unavailable(mode, error, detected, include_env_probe)
        category = classify_sensitive_window(
            window["app_name"], window["app_class"], window["title"]
        )
        if mode == "summary":
            return _summary_success("win32", window, category, include_env_probe)
        if category is not None:
            return _denied_capture(window, category, include_env_probe)
        raw_image, error = _win32_capture_png(hwnd, window.get("geometry"))
        if error is not None:
            return _unavailable(mode, error, detected, include_env_probe)
        return _capture_success("win32", window, raw_image, include_env_probe)

    return _unavailable(
        mode,
        "requested desktop backend is unavailable",
        detected,
        include_env_probe,
    )


def _read_request():
    raw = sys.stdin.buffer.read()
    if not raw.strip():
        return {}
    try:
        data = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return None
    if not isinstance(data, dict):
        return None
    return data


def main():
    data = _read_request()
    if data is None:
        response = _error_response(
            "INVALID_INPUT", "stdin must contain a single valid JSON object"
        )
    else:
        try:
            response = _handle_request(data)
        except Exception:
            response = _error_response(
                "INTERNAL_ERROR", "unexpected desktop-eye extension failure"
            )
    encoded = json.dumps(
        response, ensure_ascii=False, separators=(",", ":")
    ).encode("utf-8")
    try:
        sys.stdout.buffer.write(encoded)
        sys.stdout.buffer.flush()
    except BrokenPipeError:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
