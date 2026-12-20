#!/usr/bin/env python3
"""Run the installed ZzzResolution worker through ADB (no root required)."""

import argparse
import json
import re
import shlex
import subprocess
import sys

PACKAGE = "io.rikka.zzzresolution"
GAMES = ["com.HoYoverse.Nap", "com.miHoYo.Nap", "com.miHoYo.Nap.bilibili"]
PREFIX = "ZZZ_SCALE "


def main():
    parser = argparse.ArgumentParser(
        description="通过 ADB 调用绝区零分辨率助手，仅调整所选区服本次启动的游戏绘制区域",
        allow_abbrev=False,
    )
    parser.add_argument("-s", "--serial", help="ADB 设备序列号，默认使用 ANDROID_SERIAL")
    parser.add_argument("--root", action="store_true", help="通过设备上的 su 执行")
    parser.add_argument("--pkg", choices=GAMES, help="游戏包名，默认自动检测已安装的区服")
    parser.add_argument("--restart", action="store_true",
                        help="同意关闭并重启当前游戏，请先保存进度（仅 launch/apply/normal）")
    parser.add_argument("action", choices=["status", "launch", "apply", "normal", "resume", "restore"],
                        help="launch/apply 按比例启动，normal 按游戏画质启动，默认不停止运行中的游戏")
    parser.add_argument("percent", nargs="?", type=int, help="50 到 100 之间的 5 的整数倍（仅 launch/apply）")
    args = parser.parse_intermixed_args()

    action = args.action
    if action in ("launch", "apply"):
        if args.percent not in range(50, 101, 5):
            parser.error(f"{action} 需要指定 50 到 100 之间的比例，步长为 5")
        if args.restart:
            action = "restart"
    elif args.percent is not None:
        parser.error("只有 launch/apply 接受比例参数")
    elif args.restart:
        if action != "normal":
            parser.error("只有 launch/apply/normal 接受 --restart")
        action = "restart-normal"

    def shell(*command):
        target = ["-s", args.serial] if args.serial else []
        return subprocess.check_output(
            ["adb", *target, "shell", shlex.join(command)], text=True, timeout=90
        ).strip()

    user = shell("am", "get-current-user")
    if not user.isdecimal():
        raise RuntimeError("无法识别 Android 用户")

    pkg = args.pkg
    if not pkg:
        for candidate in GAMES:
            try:
                if "package:/" in shell("pm", "path", "--user", user, candidate):
                    pkg = candidate
                    break
            except subprocess.CalledProcessError:
                continue
        if not pkg:
            raise RuntimeError("未在设备上找到已安装的绝区零")

    paths = shell("pm", "path", "--user", user, PACKAGE)
    apk = next((line[8:] for line in paths.splitlines()
                if re.fullmatch(r"package:/[^\n]+/base\.apk", line)), None)
    if not apk:
        raise RuntimeError("请先安装绝区零分辨率助手")

    command = ["env", f"CLASSPATH={apk}", "/system/bin/app_process", "/system/bin",
               PACKAGE + ".PixelWorker", user, pkg, action, str(args.percent or 0)]
    if args.root:
        # AOSP userdebug su takes a UID and argv. Magisk-style su takes a shell string.
        # Select the syntax before executing the action so a failed launch isn't run twice.
        help_text = shell("sh", "-c", "su --help 2>&1 || true")
        if "su [WHO [COMMAND...]]" in help_text:
            result = shell("su", "0", *command)
        else:
            result = shell("su", "-c", shlex.join(command))
    else:
        result = shell(*command)
    line = next((s for s in result.splitlines() if s.startswith(PREFIX)), None)
    if line is None:
        raise RuntimeError("助手未返回结果，请检查安装和授权状态")
    data = json.loads(line[len(PREFIX):])
    if "error" in data:
        raise RuntimeError(data["error"])
    print(json.dumps(data, ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError, ValueError) as error:
        sys.exit(str(error))
