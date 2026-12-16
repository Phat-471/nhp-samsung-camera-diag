#!/usr/bin/env python3
"""
NHP CameraDiag - Companion PC ADB Hardware & HAL Doctor
Reads low-level CameraService, HAL, and Kernel camera error signatures over USB ADB.
"""

import re
import subprocess
import sys
from datetime import datetime


def run_adb(args: list[str], timeout: int = 15) -> tuple[int, str]:
    cmd = ["adb", *args]
    try:
        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
        return proc.returncode, (proc.stdout or "") + (proc.stderr or "")
    except FileNotFoundError:
        return 127, "Khong tim thay lenh 'adb'. Hay cai Android Platform-Tools hoac them vao PATH."
    except subprocess.TimeoutExpired:
        return 124, f"Qua thoi gian cho lenh: {' '.join(cmd)}"


def check_device() -> str | None:
    code, out = run_adb(["devices", "-l"])
    if code != 0:
        print(f"[LOI] {out}")
        return None
    lines = [ln.strip() for ln in out.splitlines()[1:] if ln.strip() and "device" in ln]
    if not lines:
        print("[CHUA KET NOI] Khong thay dien thoai nao qua USB ADB (hay bat USB Debugging).")
        return None
    print(f"[THIET BI] {lines[0]}")
    return lines[0]


def inspect_dumpsys_camera() -> dict:
    _, dump = run_adb(["shell", "dumpsys", "media.camera"], timeout=20)
    summary = {
        "devices_header": [],
        "active_clients": [],
        "events": [],
        "reject_or_evict": [],
        "device_statuses": [],
    }
    in_events = False
    for line in dump.splitlines():
        s = line.strip()
        if s.startswith("Number of camera devices") or s.startswith("Device ") and "maps to" in s:
            summary["devices_header"].append(s)
        if s.startswith("== Camera device ") and "dynamic info" in s:
            summary["device_statuses"].append(s)
        if s.startswith("== Camera service events log"):
            in_events = True
            continue
        if in_events:
            if s.startswith("==") or not s:
                if len(summary["events"]) > 0:
                    in_events = False
                continue
            if len(summary["events"]) < 25:
                summary["events"].append(s)
            if any(k in s for k in ("REJECT", "DENIED", "EVICT", "DIED", "ERROR")):
                summary["reject_or_evict"].append(s)
    return summary


def inspect_logcat_camera_errors() -> list[str]:
    _, out = run_adb(["logcat", "-d", "-b", "all", "-t", "1200"], timeout=20)
    pattern = re.compile(
        r"(CameraService|Camera3|cameraserver|configureStreams|onConfigureFailed|onError|"
        r"probe failed|i2c.*cam|mipi|regulator|camx|fimc-is|Sensor.*fail|EVICT|REJECT)",
        re.IGNORECASE,
    )
    hits = [ln.strip() for ln in out.splitlines() if pattern.search(ln)]
    return hits[-35:]


def main() -> int:
    print(f"=== NHP CAMERADIAG - PC ADB DOCTOR ({datetime.now().strftime('%Y-%m-%d %H:%M:%S')}) ===")
    if not check_device():
        return 1

    _, model = run_adb(["shell", "getprop", "ro.product.model"])
    _, android_ver = run_adb(["shell", "getprop", "ro.build.version.release"])
    print(f"Model: {model.strip()} | Android: {android_ver.strip()}\n")

    dump_info = inspect_dumpsys_camera()
    print("--- 1. TRANG THAI CAMERA SERVICE (dumpsys media.camera) ---")
    for line in dump_info["devices_header"]:
        print(" ", line)
    print("Trang thai tung ID:")
    for st in dump_info["device_statuses"]:
        print(" ", st)

    print("\n--- 2. SU KIEN XUNG DOT / NGAT KET NOI (REJECT / EVICT / DIED) ---")
    if dump_info["reject_or_evict"]:
        for ev in dump_info["reject_or_evict"][:15]:
            print(" !", ev)
    else:
        print(" (Khong ghi nhan REJECT/EVICT/DIED trong lich su gan day)")

    print("\n--- 3. LOI TANG HAL / KERNEL TRONG LOGCAT ---")
    hits = inspect_logcat_camera_errors()
    if hits:
        for h in hits[-20:]:
            print(" *", h)
    else:
        print(" (Khong thay dong loi camera/HAL nao trong 1200 dong logcat gan nhat)")

    return 0


if __name__ == "__main__":
    sys.exit(main())
