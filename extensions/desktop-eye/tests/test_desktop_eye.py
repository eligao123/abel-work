import base64
import hashlib
import io
import json
import random
import struct
import subprocess
import sys
import unittest
import zlib
from pathlib import Path
from unittest import mock

EXT_DIR = Path(__file__).resolve().parents[1]
SCRIPT = EXT_DIR / "desktop_eye.py"
sys.path.insert(0, str(EXT_DIR))
import desktop_eye  # noqa: E402


def run_script(payload=None, raw_input=None, env=None):
    if raw_input is None:
        stdin = "" if payload is None else json.dumps(payload, ensure_ascii=False)
    else:
        stdin = raw_input
    proc = subprocess.run(
        [sys.executable, str(SCRIPT)],
        input=stdin,
        text=True,
        capture_output=True,
        env=env,
        timeout=10,
        check=False,
    )
    if proc.returncode != 0:
        raise AssertionError("script exited non-zero: %s" % proc.stderr)
    if proc.stderr != "":
        raise AssertionError("script polluted stderr: %r" % proc.stderr)
    try:
        data = json.loads(proc.stdout)
    except ValueError as error:
        raise AssertionError("stdout is not a single JSON object: %r (%s)" % (proc.stdout, error))
    if not isinstance(data, dict):
        raise AssertionError("stdout JSON is not an object: %r" % data)
    return data


class SensitiveClassifierTests(unittest.TestCase):
    def test_all_three_rule_categories_and_clean_window(self):
        cases = [
            ("KeePassXC", "keepassxc", "Passwords", "password_manager"),
            ("Firefox", "firefox", "InPrivate browsing", "private_browsing"),
            ("Firefox", "firefox", "搜索 无痕 模式", "private_browsing"),
            ("pinentry-qt", "pinentry", "Enter PIN", "auth_dialog"),
            ("Unknown", "app", "Authentication Required", "auth_dialog"),
        ]
        for app_name, app_class, title, expected in cases:
            with self.subTest(title=title):
                self.assertEqual(
                    desktop_eye.classify_sensitive_window(app_name, app_class, title),
                    expected,
                )
        self.assertIsNone(
            desktop_eye.classify_sensitive_window(
                "Mozilla Firefox", "firefox", "Example Domain"
            )
        )


class AdaptiveCaptureTests(unittest.TestCase):
    def _large_png(self, noisy):
        try:
            from PIL import Image, ImageChops
        except Exception:
            self.skipTest("Pillow unavailable")
        width, height = 1280, 720
        if noisy:
            pixels = random.Random(1337).randbytes(width * height * 3)
            image = Image.frombytes("RGB", (width, height), pixels)
        else:
            base = Image.linear_gradient("L").resize(
                (width, height), Image.Resampling.BILINEAR
            )
            noise = Image.effect_noise((width, height), 32)
            image = Image.merge("RGB", (base, noise, ImageChops.invert(base)))
        buffer = io.BytesIO()
        image.save(buffer, format="PNG")
        return buffer.getvalue()

    def test_oversized_png_is_adaptively_compressed_under_cap(self):
        raw = self._large_png(False)
        self.assertGreater(len(raw), desktop_eye.MAX_RAW_IMAGE_BYTES)
        result = desktop_eye._capture_success(
            "mock", desktop_eye.MOCK_SCENES["normal"], raw, False
        )
        self.assertEqual(result["status"], "ok")
        self.assertLessEqual(result["byte_len"], desktop_eye.MAX_RAW_IMAGE_BYTES)
        decoded = base64.b64decode(result["image_base64"])
        self.assertTrue(decoded.startswith(desktop_eye.PNG_SIGNATURE))
        self.assertEqual(hashlib.sha256(decoded).hexdigest(), result["sha256"])
        self.assertLess(result["width"], 1280)
        self.assertLess(result["height"], 720)

    def test_uncompressible_noise_fails_closed(self):
        raw = self._large_png(True)
        self.assertGreater(len(raw), desktop_eye.MAX_RAW_IMAGE_BYTES)
        result = desktop_eye._capture_success(
            "mock", desktop_eye.MOCK_SCENES["normal"], raw, False
        )
        self.assertEqual(result["status"], "error")
        self.assertEqual(result["error_code"], "CAPTURE_TOO_LARGE")
        self.assertEqual(result["actual_raw_bytes"], len(raw))
        self.assertNotIn("image_base64", result)

    def test_pillow_unavailable_and_sensitive_window_remain_safe(self):
        raw = b"oversized-without-pillow" * 4096
        with mock.patch.object(desktop_eye, "_load_pillow", return_value=None):
            result = desktop_eye._capture_success(
                "mock", desktop_eye.MOCK_SCENES["normal"], raw, False
            )
        self.assertEqual(result["status"], "error")
        self.assertEqual(result["error_code"], "CAPTURE_TOO_LARGE")
        with mock.patch.object(
            desktop_eye,
            "_encode_png_within_budget",
            side_effect=AssertionError("resize before sensitive-window denial"),
        ):
            denied = desktop_eye._handle_request(
                {
                    "mode": "capture",
                    "backend": "mock",
                    "mock_scene": "password_manager",
                }
            )
        self.assertEqual(denied["status"], "denied")
        self.assertEqual(denied["error_code"], "SENSITIVE_WINDOW_DENIED")
        self.assertTrue(denied["window"]["sensitive"])


class DesktopEyeEntrypointTests(unittest.TestCase):
    def test_summary_normal_and_sensitive_redaction(self):
        normal = run_script({"mode": "summary", "backend": "mock", "mock_scene": "normal"})
        self.assertEqual(normal["status"], "ok")
        self.assertEqual(normal["mode"], "summary")
        self.assertEqual(normal["backend"], "mock")
        window = normal["active_window"]
        self.assertEqual(window["app_name"], "Mozilla Firefox")
        self.assertEqual(window["app_class"], "firefox")
        self.assertEqual(window["title"], "Example Domain - Mozilla Firefox")
        self.assertFalse(window["sensitive"])
        self.assertTrue(window["capture_allowed"])
        self.assertIsNone(window["redacted_reason"])
        self.assertEqual(normal["window_count"], 1)

        scenes = {
            "password_manager": "password_manager",
            "incognito": "private_browsing",
            "pinentry": "auth_dialog",
        }
        for scene, expected_reason in scenes.items():
            with self.subTest(scene=scene):
                result = run_script(
                    {"mode": "summary", "backend": "mock", "mock_scene": scene}
                )
                self.assertEqual(result["status"], "ok")
                active = result["active_window"]
                self.assertTrue(active["sensitive"])
                self.assertFalse(active["capture_allowed"])
                self.assertEqual(active["redacted_reason"], expected_reason)
                self.assertEqual(active["title"], "[REDACTED_SENSITIVE_WINDOW]")
                raw_title = desktop_eye.MOCK_SCENES[scene]["title"]
                self.assertNotIn(raw_title, json.dumps(result, ensure_ascii=False))

    def test_capture_normal_sensitive_and_oversize(self):
        normal = run_script({"mode": "capture", "backend": "mock", "mock_scene": "normal"})
        self.assertEqual(normal["status"], "ok")
        self.assertEqual(normal["mime_type"], "image/png")
        self.assertEqual(normal["width"], 16)
        self.assertEqual(normal["height"], 16)
        self.assertLessEqual(normal["byte_len"], desktop_eye.MAX_RAW_IMAGE_BYTES)
        raw = base64.b64decode(normal["image_base64"])
        self.assertEqual(len(raw), normal["byte_len"])
        self.assertTrue(raw.startswith(b"\x89PNG\r\n\x1a\n"))
        self.assertEqual(hashlib.sha256(raw).hexdigest(), normal["sha256"])

        offset = 8
        chunks = {}
        while offset < len(raw):
            (length,) = struct.unpack(">I", raw[offset : offset + 4])
            chunk_type = raw[offset + 4 : offset + 8]
            chunk_data = raw[offset + 8 : offset + 8 + length]
            chunks[chunk_type] = chunk_data
            offset += 12 + length
        self.assertEqual(offset, len(raw))
        width, height, depth, color_type = struct.unpack(">IIBB", chunks[b"IHDR"][:10])
        self.assertEqual((width, height, depth, color_type), (16, 16, 8, 2))
        self.assertEqual(len(zlib.decompress(chunks[b"IDAT"])), 16 * (1 + 16 * 3))
        encoded_size = len(json.dumps(normal, separators=(",", ":")).encode("utf-8"))
        self.assertLess(encoded_size, 64 * 1024)

        scenes = {
            "password_manager": "password_manager",
            "incognito": "private_browsing",
            "pinentry": "auth_dialog",
        }
        for scene, expected_reason in scenes.items():
            with self.subTest(scene=scene):
                denied = run_script(
                    {"mode": "capture", "backend": "mock", "mock_scene": scene}
                )
                self.assertEqual(denied["status"], "denied")
                self.assertEqual(denied["mode"], "capture")
                self.assertEqual(denied["error_code"], "SENSITIVE_WINDOW_DENIED")
                self.assertEqual(denied["denied_reason"], expected_reason)
                self.assertFalse(denied["capture_allowed"])
                self.assertTrue(denied["window"]["sensitive"])
                self.assertEqual(denied["window"]["title"], "[REDACTED_SENSITIVE_WINDOW]")
                self.assertNotIn("image_base64", denied)
                raw_title = desktop_eye.MOCK_SCENES[scene]["title"]
                self.assertNotIn(raw_title, json.dumps(denied, ensure_ascii=False))

        oversize = run_script(
            {"mode": "capture", "backend": "mock", "mock_scene": "oversize"}
        )
        self.assertEqual(oversize["status"], "error")
        self.assertEqual(oversize["error_code"], "CAPTURE_TOO_LARGE")
        self.assertEqual(oversize["max_raw_bytes"], 42 * 1024)
        self.assertGreater(oversize["actual_raw_bytes"], 42 * 1024)
        self.assertNotIn("image_base64", oversize)

    def test_auto_without_desktop_env_is_unavailable(self):
        clean_env = {"PATH": "/usr/bin:/bin", "LC_ALL": "C.UTF-8"}
        for mode in ("summary", "capture"):
            with self.subTest(mode=mode):
                result = run_script(
                    {"mode": mode, "backend": "auto"}, env=clean_env
                )
                self.assertEqual(result["status"], "unavailable")
                self.assertEqual(result["mode"], mode)
                self.assertEqual(result["error_code"], "DESKTOP_BACKEND_UNAVAILABLE")
                self.assertEqual(result["detected_session"], "none")
                self.assertIn("message", result)

    def test_invalid_mode_and_protocol_errors(self):
        invalid = run_script({"mode": "record_video", "backend": "mock"})
        self.assertEqual(invalid["status"], "error")
        self.assertEqual(invalid["error_code"], "INVALID_MODE")

        malformed = run_script(raw_input="{not-json")
        self.assertEqual(malformed["status"], "error")
        self.assertEqual(malformed["error_code"], "INVALID_INPUT")

        non_object = run_script(raw_input="[]")
        self.assertEqual(non_object["status"], "error")
        self.assertEqual(non_object["error_code"], "INVALID_INPUT")

    def test_env_probe_reports_booleans_without_values(self):
        env = {
            "PATH": "/usr/bin:/bin",
            "LC_ALL": "C.UTF-8",
            "DISPLAY": ":9876-secret-display",
            "SECRET_TOKEN": "super-secret-token-value",
        }
        result = run_script(
            {
                "mode": "summary",
                "backend": "mock",
                "mock_scene": "normal",
                "include_env_probe": True,
            },
            env=env,
        )
        probe = result["env_probe"]
        self.assertTrue(probe["allowlisted_present"]["DISPLAY"])
        for name in desktop_eye.DESKTOP_ENV_ALLOWLIST:
            self.assertIsInstance(probe["allowlisted_present"][name], bool)
        self.assertFalse(probe["non_allowlisted_absent"]["SECRET_TOKEN"])
        rendered = json.dumps(result, ensure_ascii=False)
        self.assertNotIn(":9876-secret-display", rendered)
        self.assertNotIn("super-secret-token-value", rendered)


class WindowsDesktopEyeTests(unittest.TestCase):
    def test_windows_sensitive_window_rules(self):
        cases = [
            ("consent.exe", "Credential Dialog Xaml Host", "User Account Control", "auth_dialog"),
            ("consent.exe", "UAC", "用户帐户控制", "auth_dialog"),
            ("CredentialUIBroker.exe", "CredDialog", "Windows Hello", "auth_dialog"),
            ("explorer.exe", "CabinetWClass", "BitLocker Drive Encryption", "auth_dialog"),
            ("msedge.exe", "Chrome_WidgetWin_1", "InPrivate - Microsoft Edge", "private_browsing"),
            ("Windows", "ControlPanel", "Credential Manager", "password_manager"),
        ]
        for app_name, app_class, title, expected in cases:
            with self.subTest(app_name=app_name, title=title):
                self.assertEqual(
                    desktop_eye.classify_sensitive_window(app_name, app_class, title),
                    expected,
                )

    def test_normalize_dpi_rect_across_scales_and_invalid_bounds(self):
        g96 = desktop_eye._normalize_dpi_rect(100, 200, 1100, 800, 96)
        self.assertEqual(g96["dpi"], 96)
        self.assertEqual(g96["dpi_scale"], 1.0)
        self.assertEqual(g96["physical_rect"], g96["logical_rect"])

        g144 = desktop_eye._normalize_dpi_rect(150, 300, 1650, 1200, 144)
        self.assertEqual(g144["dpi"], 144)
        self.assertEqual(g144["dpi_scale"], 1.5)
        self.assertEqual(g144["physical_rect"]["width"], 1500)
        self.assertEqual(g144["logical_rect"]["left"], 100)
        self.assertEqual(g144["logical_rect"]["top"], 200)
        self.assertEqual(g144["logical_rect"]["width"], 1000)
        self.assertEqual(g144["logical_rect"]["height"], 600)

        g192 = desktop_eye._normalize_dpi_rect(0, 0, 3840, 2160, 192)
        self.assertEqual(g192["dpi_scale"], 2.0)
        self.assertEqual(g192["logical_rect"]["width"], 1920)
        self.assertEqual(g192["logical_rect"]["height"], 1080)

        self.assertIsNone(desktop_eye._normalize_dpi_rect(10, 10, 10, 50, 96))
        self.assertIsNone(desktop_eye._normalize_dpi_rect(50, 20, 10, 80, 144))

    def test_encode_rgb_png_produces_valid_rgb_png(self):
        rgb = bytes([255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 0])
        raw = desktop_eye._encode_rgb_png(2, 2, rgb)
        self.assertIsNotNone(raw)
        self.assertTrue(raw.startswith(desktop_eye.PNG_SIGNATURE))
        self.assertEqual(desktop_eye._png_dimensions(raw), (2, 2))
        self.assertIsNone(desktop_eye._encode_rgb_png(2, 2, b"short"))

    def test_win32_backend_summary_and_capture_include_normalized_geometry(self):
        geometry = desktop_eye._normalize_dpi_rect(0, 0, 1500, 900, 144)
        fake_window = {
            "app_name": "Code.exe",
            "app_class": "Chrome_WidgetWin_1",
            "title": "README.md - Visual Studio Code",
            "geometry": geometry,
        }
        fake_png = desktop_eye._build_mock_png(8, 8)
        with (
            mock.patch.object(
                desktop_eye,
                "_win32_active_window",
                return_value=(fake_window, 12345, None),
            ),
            mock.patch.object(
                desktop_eye,
                "_win32_capture_png",
                return_value=(fake_png, None),
            ) as mock_capture,
        ):
            summary = desktop_eye._handle_request({"mode": "summary", "backend": "win32"})
            self.assertEqual(summary["status"], "ok")
            self.assertEqual(summary["backend"], "win32")
            self.assertFalse(summary["active_window"]["sensitive"])
            self.assertEqual(summary["active_window"]["geometry"]["dpi_scale"], 1.5)
            mock_capture.assert_not_called()

            capture = desktop_eye._handle_request({"mode": "capture", "backend": "win32"})
            self.assertEqual(capture["status"], "ok")
            self.assertEqual(capture["backend"], "win32")
            self.assertEqual(capture["window"]["geometry"]["logical_rect"]["width"], 1000)
            self.assertEqual(capture["sha256"], hashlib.sha256(fake_png).hexdigest())
            mock_capture.assert_called_once_with(12345, geometry)

    def test_win32_sensitive_window_denies_before_capture(self):
        uac_window = {
            "app_name": "consent.exe",
            "app_class": "Credential Dialog Xaml Host",
            "title": "User Account Control - Approve Elevation",
            "geometry": desktop_eye._normalize_dpi_rect(100, 100, 900, 700, 144),
        }
        with (
            mock.patch.object(
                desktop_eye,
                "_win32_active_window",
                return_value=(uac_window, 999, None),
            ),
            mock.patch.object(
                desktop_eye,
                "_win32_capture_png",
                side_effect=AssertionError("must never capture sensitive Win32 window"),
            ),
        ):
            denied = desktop_eye._handle_request({"mode": "capture", "backend": "win32"})
        self.assertEqual(denied["status"], "denied")
        self.assertEqual(denied["error_code"], "SENSITIVE_WINDOW_DENIED")
        self.assertEqual(denied["denied_reason"], "auth_dialog")
        self.assertEqual(denied["window"]["title"], "[REDACTED_SENSITIVE_WINDOW]")
        self.assertNotIn("Approve Elevation", json.dumps(denied, ensure_ascii=False))
        self.assertNotIn("image_base64", denied)


if __name__ == "__main__":
    unittest.main()
