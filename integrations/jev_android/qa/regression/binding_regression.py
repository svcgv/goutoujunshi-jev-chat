#!/usr/bin/env python3
"""End-to-end synthetic regression for overlay contact binding and recognition."""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import socket
import struct
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path


PACKAGE = "com.goutoujunshi.chat"
WECHAT = "com.tencent.mm"
QQ = "com.tencent.mobileqq"
TAOBAO = "com.taobao.taobao"
DOUYIN = "com.ss.android.ugc.aweme"


@dataclass(frozen=True)
class CapturedText:
    text: str
    x: float
    y: float
    width: float
    height: float

    @property
    def center(self) -> tuple[int, int]:
        return (
            round((self.x + self.width / 2) * 1080),
            round((1 - self.y - self.height / 2) * 2340),
        )


class QaFailure(RuntimeError):
    pass


class Qa:
    def __init__(self, serial: str, out: Path) -> None:
        self.serial = serial
        self.out = out
        self.adb_bin = os.environ.get(
            "ADB_BIN", str(Path.home() / "Library/Android/sdk/platform-tools/adb")
        )
        self.qa_root = Path(__file__).resolve().parent.parent
        self.pass_count = 0
        self.capture_index = 0
        self.last_rows: list[CapturedText] = []
        self.last_image: Path | None = None

    def adb(self, *args: str, check: bool = True) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [self.adb_bin, "-s", self.serial, *args],
            check=check,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )

    def shell(self, command: str, check: bool = True) -> str:
        return self.adb("shell", command, check=check).stdout

    def pass_(self, message: str) -> None:
        self.pass_count += 1
        print(f"PASS {message}", flush=True)

    def assert_contains(self, label: str, rows: list[CapturedText], needle: str) -> None:
        if any(needle in row.text for row in rows):
            self.pass_(f"{label}: contains {needle}")
            return
        raise QaFailure(f"{label}: missing {needle}")

    def assert_not_contains(self, label: str, rows: list[CapturedText], needle: str) -> None:
        if any(needle in row.text for row in rows):
            raise QaFailure(f"{label}: unexpected {needle}")
        self.pass_(f"{label}: absent {needle}")

    def capture(self, stem: str | None = None) -> list[CapturedText]:
        self.capture_index += 1
        name = stem or f"capture-{self.capture_index:03d}"
        image = self.out / f"{name}.png"
        boxes = self.out / f"{name}.tsv"
        with image.open("wb") as handle:
            subprocess.run(
                [self.adb_bin, "-s", self.serial, "exec-out", "screencap", "-p"],
                check=True,
                stdout=handle,
            )
        self.last_image = image
        ocr = subprocess.run(
            [
                "swift",
                str(self.qa_root / "regression/ocr_text.swift"),
                str(image),
                "--boxes",
            ],
            check=True,
            text=True,
            stdout=subprocess.PIPE,
        ).stdout
        boxes.write_text(ocr, encoding="utf-8")
        rows: list[CapturedText] = []
        for line in ocr.splitlines():
            parts = line.split("\t")
            if len(parts) != 2:
                continue
            values = [float(value) for value in parts[1].split(", ")]
            if len(values) != 4:
                continue
            rows.append(CapturedText(parts[0], *values))
        self.last_rows = rows
        return rows

    def screenshot(self, stem: str) -> Path:
        image = self.out / f"{stem}.png"
        with image.open("wb") as handle:
            subprocess.run(
                [self.adb_bin, "-s", self.serial, "exec-out", "screencap", "-p"],
                check=True,
                stdout=handle,
            )
        self.last_image = image
        return image

    def bubble_green_pixels(self, image: Path, center: tuple[int, int]) -> int:
        bmp = image.with_suffix(".bmp")
        subprocess.run(
            ["sips", "-s", "format", "bmp", str(image), "--out", str(bmp)],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        data = bmp.read_bytes()
        offset = struct.unpack_from("<I", data, 10)[0]
        width, height = struct.unpack_from("<ii", data, 18)
        bits = struct.unpack_from("<H", data, 28)[0]
        bytes_per_pixel = bits // 8
        stride = ((width * bits + 31) // 32) * 4
        cx, cy = center
        count = 0
        for y in range(max(0, cy - 95), min(abs(height), cy + 96)):
            for x in range(max(0, cx - 95), min(width, cx + 96)):
                index = offset + y * stride + x * bytes_per_pixel
                blue, green, red = data[index:index + 3]
                if red < 205 and green - red >= 15 and green - blue >= 4:
                    count += 1
        return count

    def wait(self, needle: str, stem: str, attempts: int = 12) -> list[CapturedText]:
        for attempt in range(1, attempts + 1):
            rows = self.capture(f"{stem}-{attempt}")
            if any(needle in row.text for row in rows):
                return rows
            time.sleep(0.5)
        raise QaFailure(f"timed out waiting for {needle}")

    def tap_row(self, row: CapturedText) -> None:
        x, y = row.center
        self.shell(f"input touchscreen tap {x} {y}")

    def tap_contains(
        self,
        needle: str,
        stem: str,
        *,
        occurrence: int = 1,
        from_bottom: bool = False,
    ) -> list[CapturedText]:
        rows = self.capture(stem)
        matches = [row for row in rows if needle in row.text]
        if not matches:
            raise QaFailure(f"tap target missing: {needle}")
        matches.sort(key=lambda row: row.center[1], reverse=from_bottom)
        self.tap_row(matches[occurrence - 1])
        return rows

    def tap_contains_scrolling(self, needle: str, stem: str) -> list[CapturedText]:
        row = self.find_contains_scrolling(needle, stem)
        self.tap_row(row)
        return self.last_rows

    def find_contains_scrolling(self, needle: str, stem: str) -> CapturedText:
        for attempt in range(1, 6):
            rows = self.capture(f"{stem}-{attempt}")
            matches = [row for row in rows if needle in row.text]
            if matches:
                return matches[0]
            windows = self.shell("dumpsys window windows")
            windows_path = self.out / f"{stem}-windows-{attempt}.txt"
            windows_path.write_text(windows, encoding="utf-8")
            geometry = subprocess.run(
                [
                    sys.executable,
                    str(self.qa_root / "regression/window_point.py"),
                    "panel-swipe",
                    str(windows_path),
                ],
                text=True,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            if geometry.returncode != 0 or not geometry.stdout.strip():
                break
            x, start_y, end_y = (int(value) for value in geometry.stdout.split())
            self.shell(
                f"input touchscreen swipe {x} {start_y} {x} {end_y} 800"
            )
            time.sleep(0.6)
        raise QaFailure(f"tap target missing after scrolling: {needle}")

    def verify_hide_latency(
        self, bubble: tuple[int, int], hide_row: CapturedText, stem: str
    ) -> None:
        before = self.screenshot(f"{stem}-before")
        before_pixels = self.bubble_green_pixels(before, bubble)
        if before_pixels < 100:
            raise QaFailure(f"bubble not visible before hide: pixels={before_pixels}")

        started = time.monotonic()
        self.tap_row(hide_row)
        visual_hidden_at: float | None = None
        windows_removed_at: float | None = None
        samples: list[str] = []
        for attempt in range(1, 20):
            image = self.screenshot(f"{stem}-after-{attempt}")
            elapsed = time.monotonic() - started
            pixels = self.bubble_green_pixels(image, bubble)
            windows = len(self.overlay_windows())
            samples.append(
                f"attempt={attempt} elapsed={elapsed:.3f}s pixels={pixels} windows={windows}"
            )
            if pixels < 50 and visual_hidden_at is None:
                visual_hidden_at = elapsed
            if visual_hidden_at is not None and pixels >= 50:
                (self.out / f"{stem}-samples.txt").write_text(
                    "\n".join(samples) + "\n", encoding="utf-8"
                )
                raise QaFailure(
                    f"bubble reappeared after visual hide at {elapsed:.3f}s "
                    f"(pixels={pixels})"
                )
            if windows == 0 and windows_removed_at is None:
                windows_removed_at = elapsed
            if elapsed >= 3.0:
                break
            time.sleep(0.05)

        (self.out / f"{stem}-samples.txt").write_text(
            "\n".join(samples) + "\n", encoding="utf-8"
        )
        if visual_hidden_at is None or visual_hidden_at > 3.0:
            raise QaFailure("bubble remained visually present for 3 seconds")
        if windows_removed_at is None or windows_removed_at > 3.0:
            raise QaFailure("visible overlay touch window remained for 3 seconds")
        if visual_hidden_at >= 3.0 or windows_removed_at >= 3.0:
            raise QaFailure("hide exceeded the 3-second user-visible limit")

        self.shell(f"input touchscreen tap {bubble[0]} {bubble[1]}")
        time.sleep(0.6)
        after_tap = self.screenshot(f"{stem}-tap-after")
        pixels = self.bubble_green_pixels(after_tap, bubble)
        rows = self.capture(f"{stem}-tap-state")
        if pixels >= 50 or any("狗头军师" in row.text for row in rows):
            raise QaFailure("tap at the old bubble position reopened a hidden overlay")
        self.pass_(f"visual hidden after {visual_hidden_at:.3f}s")
        self.pass_(f"touch window removed after {windows_removed_at:.3f}s")
        self.pass_("old bubble position is not interactive after hide")

    def overlay_windows(self) -> list[str]:
        text = self.shell("dumpsys window windows")
        blocks = text.split("  Window #")[1:]
        return [
            block
            for block in blocks
            if "package=com.goutoujunshi.chat appop=SYSTEM_ALERT_WINDOW" in block
            and "isVisible=true" in block
        ]

    def bubble_point(self, stem: str) -> tuple[int, int] | None:
        windows = self.shell("dumpsys window windows")
        path = self.out / f"{stem}-windows.txt"
        path.write_text(windows, encoding="utf-8")
        result = subprocess.run(
            [
                sys.executable,
                str(self.qa_root / "regression/window_point.py"),
                "bubble",
                str(path),
            ],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        if result.returncode != 0 or not result.stdout.strip():
            return None
        x, y = (int(value) for value in result.stdout.split())
        return x, y

    def assert_overlay_visible(self, label: str, minimum: int = 1) -> None:
        for _ in range(20):
            windows = self.overlay_windows()
            if len(windows) >= minimum:
                self.pass_(f"{label}: {len(windows)} visible overlay window(s)")
                return
            time.sleep(0.25)
        raise QaFailure(f"{label}: overlay window missing")

    def assert_overlay_hidden(self, label: str) -> None:
        maximum = 0
        for attempt in range(1, 81):
            count = len(self.overlay_windows())
            maximum = max(maximum, count)
            if count == 0:
                self.pass_(
                    f"{label}: no visible overlay after long-press hide "
                    f"(probe {attempt})"
                )
                return
            time.sleep(0.15)
        raise QaFailure(f"{label}: {maximum} overlay window(s) remained visible")

    def pid(self) -> str:
        return self.shell(f"pidof {PACKAGE}").strip()

    def install_apk(self, path: Path) -> None:
        self.adb("install", "-r", str(path))

    def seed_preferences(self) -> None:
        prefs = self.out / "jev_assistant.xml"
        subprocess.run(
            [sys.executable, str(self.qa_root / "regression/seed_test_prefs.py"), str(prefs)],
            check=True,
        )
        self.adb("push", str(prefs), "/data/local/tmp/jev_assistant.xml")
        self.shell(f"run-as {PACKAGE} mkdir -p shared_prefs")
        self.shell(
            f"run-as {PACKAGE} cp /data/local/tmp/jev_assistant.xml "
            "shared_prefs/jev_assistant.xml"
        )
        self.shell("rm -f /data/local/tmp/jev_assistant.xml")

    def seed_contacts(self) -> None:
        fixture = self.qa_root / "fixtures/contacts_stress.json"
        remote = "/data/local/tmp/contacts_stress.json"
        self.adb("push", str(fixture), remote)
        self.shell(f"run-as {PACKAGE} mkdir -p files/kb")
        self.shell(f"run-as {PACKAGE} cp {remote} files/kb/contacts.json")
        self.shell(f"rm -f {remote}")

    def configure_device(self) -> None:
        self.shell("settings put global window_animation_scale 0")
        self.shell("settings put global transition_animation_scale 0")
        self.shell("settings put global animator_duration_scale 0")
        self.shell("input keyevent 82")
        self.shell("wm dismiss-keyguard", check=False)
        self.shell(f"appops set {PACKAGE} SYSTEM_ALERT_WINDOW allow")
        self.shell(
            "settings put secure enabled_accessibility_services "
            f"{PACKAGE}/com.google.android.accessibility.selecttospeak.SelectToSpeakService"
        )
        self.shell("settings put secure accessibility_enabled 0", check=False)
        time.sleep(0.4)
        self.shell("settings put secure accessibility_enabled 1")
        self.shell(f"pm grant {PACKAGE} android.permission.POST_NOTIFICATIONS", check=False)
        for _ in range(30):
            text = self.shell("dumpsys accessibility")
            if "Bound services:{" in text and "狗头军师 Jev Chat" in text.split("Bound services:{", 1)[1].split("}", 1)[0]:
                self.pass_("accessibility service bound")
                return
            time.sleep(0.3)
        raise QaFailure("accessibility service did not bind")

    def launch_chat(
        self, package: str, title: str, *, hide_title: bool = False, menu: bool = True
    ) -> list[CapturedText]:
        # A user switching conversations first leaves the previous floating
        # panel. Collapse it so the next binding summary is evaluated against
        # the new chat instead of a still-open stale menu.
        current = self.capture("before-chat-switch")
        if any("狗头军师" in row.text for row in current):
            self.back()
        # The synthetic harness is a single Activity. Recreate it so a title or
        # app switch produces a real foreground window transition instead of
        # mutating text inside an already-resumed window.
        self.shell(f"am force-stop {package}")
        time.sleep(0.5)
        command = (
            f"am start -n {package}/com.jev.qa.chat.MainActivity "
            f"--es qa_title {title}"
        )
        if hide_title:
            command += " --ez qa_hide_title true"
        self.shell(command)
        time.sleep(1.8)
        if menu:
            return self.open_menu()
        return self.capture(f"chat-{package.rsplit('.', 1)[-1]}-{title}")

    def open_menu(self) -> list[CapturedText]:
        for attempt in range(1, 7):
            rows = self.capture(f"menu-probe-{attempt}")
            if any(row.text == "狗头军师" for row in rows) and any(
                "绑定对象" in row.text for row in rows
            ):
                self.assert_overlay_visible("floating menu", minimum=2)
                return rows
            if any(row.text == "狗头军师" for row in rows):
                # The header and the action list can be exposed one frame apart.
                time.sleep(0.6)
                rows = self.capture(f"menu-content-{attempt}")
                if any("绑定对象" in row.text for row in rows):
                    return rows
            point = self.bubble_point(f"open-menu-{attempt}")
            if point is None:
                time.sleep(0.5)
                continue
            x, y = point
            self.shell(f"input touchscreen swipe {x} {y} {x + 1} {y} 100")
            time.sleep(0.8)
        raise QaFailure("floating menu did not open")

    def open_binding(self) -> list[CapturedText]:
        self.tap_contains("绑定对象", "open-binding", from_bottom=True)
        rows = self.capture("binding-editor-probe")
        for attempt in range(1, 5):
            if any("选择已有对象" in row.text for row in rows):
                break
            rows = self.scroll_panel_to_top()
        if not any("选择已有对象" in row.text for row in rows):
            raise QaFailure("timed out waiting for 选择已有对象")
        self.assert_contains("binding editor", rows, "确认绑定")
        return rows

    def expand_picker(self) -> list[CapturedText]:
        before = len(self.overlay_windows())
        self.tap_contains("选择已有对象", "open-picker")
        rows = self.wait("收起已有对象列表", "picker-expanded")
        after = len(self.overlay_windows())
        if before < 1 or after < 1:
            raise QaFailure(f"picker hid overlay: before={before} after={after}")
        self.pass_(f"picker stays inside overlay: before={before} after={after}")
        return rows

    def scroll_picker(self, rows: list[CapturedText]) -> list[CapturedText]:
        windows = self.shell("dumpsys window windows")
        windows_path = self.out / "picker-scroll-windows.txt"
        windows_path.write_text(windows, encoding="utf-8")
        geometry = subprocess.run(
            [
                sys.executable,
                str(self.qa_root / "regression/window_point.py"),
                "panel-swipe",
                str(windows_path),
            ],
            check=True,
            text=True,
            stdout=subprocess.PIPE,
        ).stdout.strip()
        x, start_y, end_y = (int(value) for value in geometry.split())
        middle_y = (start_y + end_y) // 2
        step = min(300, max(120, abs(start_y - end_y) // 2))
        self.shell(
            f"input touchscreen swipe {x} {middle_y} {x} {middle_y - step} 650"
        )
        time.sleep(0.6)
        return self.capture("picker-scrolled")

    def scroll_panel_to_top(self) -> list[CapturedText]:
        windows = self.shell("dumpsys window windows")
        windows_path = self.out / "panel-scroll-to-top-windows.txt"
        windows_path.write_text(windows, encoding="utf-8")
        geometry = subprocess.run(
            [
                sys.executable,
                str(self.qa_root / "regression/window_point.py"),
                "panel-swipe",
                str(windows_path),
            ],
            check=True,
            text=True,
            stdout=subprocess.PIPE,
        ).stdout.strip()
        x, start_y, end_y = (int(value) for value in geometry.split())
        self.shell(f"input touchscreen swipe {x} {end_y} {x} {start_y} 800")
        time.sleep(0.6)
        return self.capture("panel-scrolled-to-top")

    def select_existing(self, contact_id: str) -> None:
        rows = self.capture(f"select-{contact_id}")
        matches = [row for row in rows if contact_id in row.text]
        if not matches:
            raise QaFailure(f"contact row not visible: {contact_id}")
        self.tap_row(matches[0])
        rows = self.wait("选择已有对象", f"selected-{contact_id}", attempts=8)
        self.assert_contains("selected existing contact", rows, "选择已有对象")

    def confirm_binding(self, expected_name: str) -> list[CapturedText]:
        self.tap_contains("确认这是同一对象", "binding-consent", occurrence=1)
        time.sleep(0.2)
        self.tap_contains("确认绑定", "binding-submit")
        rows = self.wait(f"对象：{expected_name}", "binding-saved")
        self.assert_contains("binding summary", rows, f"对象：{expected_name}")
        return rows

    def back(self) -> None:
        self.shell("input keyevent 4")
        time.sleep(0.7)

    def assert_foreign_hidden(self, package: str, title: str) -> None:
        self.shell(
            f"am start -n {package}/com.jev.qa.chat.MainActivity --es qa_title {title}"
        )
        time.sleep(1.5)
        maximum = 0
        for _ in range(10):
            maximum = max(maximum, len(self.overlay_windows()))
            time.sleep(0.25)
        if maximum:
            raise QaFailure(f"{package}: {maximum} overlay window(s) leaked")
        self.pass_(f"{package}: no overlay leak")


def ensure_mock_server(out: Path) -> subprocess.Popen[str] | None:
    with socket.socket() as sock:
        if sock.connect_ex(("127.0.0.1", 8765)) == 0:
            return None
    handle = (out / "mock-server.log").open("w", encoding="utf-8")
    process = subprocess.Popen(
        [
            sys.executable,
            str(Path(__file__).resolve().parent.parent / "mock_openai_server.py"),
            "--host",
            "127.0.0.1",
            "--port",
            "8765",
        ],
        stdout=handle,
        stderr=subprocess.STDOUT,
        text=True,
    )
    for _ in range(30):
        with socket.socket() as sock:
            if sock.connect_ex(("127.0.0.1", 8765)) == 0:
                return process
        if process.poll() is not None:
            raise QaFailure("mock model server exited during startup")
        time.sleep(0.1)
    process.terminate()
    raise QaFailure("mock model server did not start")


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", "emulator-5566"))
    parser.add_argument("--expected-sha256")
    parser.add_argument("--out", type=Path)
    parser.add_argument("--no-reset", action="store_true")
    parser.add_argument(
        "--skip-list-scroll",
        action="store_true",
        help="Continue the remaining matrix when investigating a list-scroll failure.",
    )
    args = parser.parse_args()

    apk = args.apk.resolve()
    if not apk.is_file():
        raise QaFailure(f"APK not found: {apk}")
    actual_hash = sha256(apk)
    if args.expected_sha256 and actual_hash != args.expected_sha256:
        raise QaFailure(f"APK hash mismatch: {actual_hash}")
    out = (args.out or Path(__file__).resolve().parent.parent /
           "evidence" / "20261206-stable-binding" / time.strftime("%Y%m%dT%H%M%SZ", time.gmtime()))
    out.mkdir(parents=True, exist_ok=False)
    (out / "APK_SHA256.txt").write_text(f"{actual_hash}  {apk}\n", encoding="utf-8")

    qa = Qa(args.serial, out)
    mock = ensure_mock_server(out)
    try:
        qa.install_apk(apk)
        qa.install_apk(qa.qa_root / "chat_harness/app/build/outputs/apk/wechat/debug/app-wechat-debug.apk")
        qa.install_apk(qa.qa_root / "chat_harness/app/build/outputs/apk/qq/debug/app-qq-debug.apk")
        qa.install_apk(qa.qa_root / "chat_harness/app/build/outputs/apk/taobao/debug/app-taobao-debug.apk")
        qa.install_apk(qa.qa_root / "chat_harness/app/build/outputs/apk/douyin/debug/app-douyin-debug.apk")
        if not args.no_reset:
            qa.shell(f"pm clear {PACKAGE}")
            qa.shell(f"am start -n {PACKAGE}/com.jev.probe.MainActivity")
            time.sleep(0.8)
            qa.shell(f"am force-stop {PACKAGE}")
            qa.seed_preferences()
            qa.seed_contacts()
        qa.configure_device()

        rows = qa.launch_chat(WECHAT, "小林")
        qa.assert_contains("WeChat current window", rows, "当前窗口：小林")
        qa.assert_not_contains("fresh binding is not guessed", rows, "对象：小林")
        qa.open_binding()
        rows = qa.expand_picker()
        qa.assert_contains("multiple objects visible", rows, "qa-contact-lin")
        qa.assert_contains("duplicate name A visible", rows, "qa-contact-same-a")
        if not any("qa-contact-same-b" in row.text for row in rows):
            for retry in range(1, 4):
                rows = qa.capture(f"picker-duplicate-b-retry-{retry}")
                if any("qa-contact-same-b" in row.text for row in rows):
                    break
        qa.assert_contains("duplicate name B visible", rows, "qa-contact-same-b")

        if not args.skip_list_scroll:
            found_scroll_tail = False
            for attempt in range(1, 13):
                rows = qa.scroll_picker(rows)
                if any("qa-contact-scroll-08" in row.text for row in rows):
                    found_scroll_tail = True
                    break
            if not found_scroll_tail:
                raise QaFailure("picker did not scroll to qa-contact-scroll-08")
            qa.pass_("picker scroll reaches final synthetic contact")
            qa.back()
            qa.open_menu()
        else:
            qa.back()
            qa.open_menu()

        qa.open_binding()
        qa.expand_picker()
        qa.select_existing("qa-contact-same-a")
        qa.tap_contains("选择已有对象", "reopen-picker-same-name")
        qa.wait("收起已有对象列表", "reopen-picker-same-name-expanded")
        qa.select_existing("qa-contact-same-b")
        rows = qa.capture("same-name-selected")
        qa.assert_contains("same-name B remains distinguishable", rows, "qa-contact-same-b")
        qa.back()
        rows = qa.open_menu()
        qa.assert_contains("cancel returns to menu", rows, "分析当前对话")
        qa.assert_not_contains("cancel does not save duplicate identity", rows, "对象：同名对象")

        qa.open_binding()
        qa.expand_picker()
        qa.select_existing("qa-contact-lin")
        qa.confirm_binding("小林")

        qa.launch_chat(WECHAT, "小林")
        rows = qa.capture("wechat-lin-recognized")
        qa.assert_contains("bound contact auto-recognized", rows, "对象：小林")

        qa.launch_chat(WECHAT, "小林", hide_title=True)
        rows = qa.capture("wechat-lin-title-missing")
        qa.assert_contains("title-missing asks for chat window", rows, "请进入聊天窗口")
        qa.assert_not_contains("title-missing never invents identity", rows, "对象：小林")

        qa.launch_chat(WECHAT, "小林新备注")
        rows = qa.capture("wechat-lin-title-changed")
        qa.assert_contains("title-change stays on new window", rows, "当前窗口：小林新备注")
        qa.assert_not_contains("title-change never reuses old identity", rows, "对象：小林")

        qa.launch_chat(WECHAT, "小林")
        rows = qa.capture("wechat-lin-restored")
        qa.assert_contains("original title recognizes again", rows, "对象：小林")

        qa.launch_chat(WECHAT, "小周")
        rows = qa.capture("wechat-zhou-unbound")
        qa.assert_contains("changed object is not reused", rows, "当前窗口：小周")
        qa.assert_not_contains("changed object excludes old identity", rows, "对象：小林")
        qa.open_binding()
        qa.expand_picker()
        qa.select_existing("qa-contact-zhou")
        qa.confirm_binding("小周")

        qa.launch_chat(WECHAT, "小林")
        rows = qa.capture("wechat-switch-back-lin")
        qa.assert_contains("WeChat switch back to Lin", rows, "对象：小林")
        qa.launch_chat(WECHAT, "小周")
        rows = qa.capture("wechat-switch-back-zhou")
        qa.assert_contains("WeChat switch back to Zhou", rows, "对象：小周")

        qa.launch_chat(WECHAT, "同名对象")
        rows = qa.capture("wechat-ambiguous-title")
        qa.assert_not_contains("ambiguous title selects neither duplicate A", rows, "qa-contact-same-a")
        qa.assert_not_contains("ambiguous title selects neither duplicate B", rows, "qa-contact-same-b")
        qa.open_binding()
        rows = qa.expand_picker()
        qa.assert_contains("ambiguous list contains duplicate A", rows, "qa-contact-same-a")
        qa.assert_contains("ambiguous list contains duplicate B", rows, "qa-contact-same-b")
        qa.back()
        qa.back()

        qa.launch_chat(QQ, "小林")
        rows = qa.capture("qq-lin-unbound")
        qa.assert_not_contains("QQ does not inherit WeChat binding", rows, "对象：小林")
        qa.open_binding()
        qa.expand_picker()
        qa.select_existing("qa-contact-lin")
        qa.confirm_binding("小林")

        qa.launch_chat(QQ, "小周")
        rows = qa.capture("qq-zhou-unbound")
        qa.assert_not_contains("QQ Zhou not inherited", rows, "对象：小林")
        qa.open_binding()
        qa.expand_picker()
        qa.select_existing("qa-contact-zhou")
        qa.confirm_binding("小周")
        qa.launch_chat(QQ, "小林")
        rows = qa.capture("qq-switch-back-lin")
        qa.assert_contains("QQ switch back to Lin", rows, "对象：小林")
        qa.launch_chat(QQ, "小周")
        rows = qa.capture("qq-switch-back-zhou")
        qa.assert_contains("QQ switch back to Zhou", rows, "对象：小周")

        qa.assert_foreign_hidden(TAOBAO, "商品浏览")
        qa.launch_chat(WECHAT, "小林")
        qa.assert_foreign_hidden(DOUYIN, "视频浏览")

        rows = qa.launch_chat(WECHAT, "小林")
        qa.back()
        point = qa.bubble_point("long-press-bubble")
        if point is None:
            raise QaFailure("bubble geometry unavailable for long press")
        x, y = point
        qa.shell(f"input touchscreen swipe {x} {y} {x} {y} 800")
        rows = qa.wait("截屏识别一次", "long-press-menu")
        hide_row = qa.find_contains_scrolling("隐藏助手", "long-press-hide")
        qa.verify_hide_latency((x, y), hide_row, "long-press-hide")

        logcat = qa.shell("logcat -d -v threadtime", check=False)
        (out / "final-logcat.txt").write_text(logcat, encoding="utf-8")
        if "FATAL EXCEPTION" in logcat or "Process: com.goutoujunshi.chat" in logcat:
            raise QaFailure("fatal exception found in final logcat")
        qa.pass_("no fatal exception in emulator logcat")
        (out / "RESULT.txt").write_text(
            f"PASS {qa.pass_count} checks\nAPK {apk}\nSHA256 {actual_hash}\n",
            encoding="utf-8",
        )
        print(f"Evidence: {out}")
        print(f"Binding regression passed ({qa.pass_count} checks).")
        return 0
    except Exception as exc:
        try:
            logcat = qa.shell("logcat -d -v threadtime", check=False)
            (out / "failure-logcat.txt").write_text(logcat, encoding="utf-8")
        except Exception:
            pass
        print(f"FAIL {exc}", file=sys.stderr)
        print(f"Evidence: {out}", file=sys.stderr)
        return 1
    finally:
        if mock is not None:
            mock.terminate()
            try:
                mock.wait(timeout=3)
            except subprocess.TimeoutExpired:
                mock.kill()


if __name__ == "__main__":
    raise SystemExit(main())
