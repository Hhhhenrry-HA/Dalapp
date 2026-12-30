"""Local owner terminal for the isolated cutover. No archive handling on a browser or device channel."""

import argparse
import getpass
import json
import os
from pathlib import Path
import subprocess
import sys
import warnings


class Failed(Exception):
    pass


def invoke(command, **fields):
    result = subprocess.run(command, input=json.dumps(fields).encode("ascii"), capture_output=True)
    try:
        message = json.loads(result.stdout or result.stderr)
    except ValueError:
        raise Failed("unconfirmed") from None
    if "error" in message:
        raise Failed(message["error"])
    if result.returncode or "ok" not in message:
        raise Failed("unconfirmed")
    return message["ok"]


def desktop():
    base = Path(os.environ["LOCALAPPDATA"])
    return base / "Programs/Dalapp Desktop/dalapp-host.exe", base / "Dalapp/Native/resident"


def original(action, **fields):
    if os.name == "nt":
        program, root = desktop()
        return root, invoke([program, action, root], **fields)
    import hostctl
    import layout
    root = hostctl.user_directory() / layout.ROOT
    return root, invoke([sys.executable, "-E", "-s", "-B", Path(hostctl.__file__), "owner", action], **fields)


def detached(program):
    if program is not None:
        if not program.is_absolute():
            raise Failed("path")
        return program
    if os.name == "nt":
        return desktop()[0]
    import hostctl
    import layout
    import user_service
    from linux_runtime import Failure, verified_slot
    user = hostctl.user_directory()
    try:
        with hostctl.management_lock(user):
            return verified_slot(user, user_service.managed_unit(user / layout.UNIT_DIR / layout.UNIT))
    except Failure as exc:
        raise Failed(exc.code) from None


def describe(receipt):
    print(f"来源：{receipt['source_home']}　好友：{receipt['assistant_count']}　原件：{receipt['file_count']}")
    print(f"SHA-256：{receipt['archive_sha256']}")


def perform(args):
    if not sys.stdin.isatty():
        raise Failed("terminal")
    if args.action == "export":
        if input("导出的资料未加密，其他人拿到文件就能阅读。确认导出请输入 Y：").strip().upper() != "Y":
            return
        if args.copy is None:
            root, result = original("export")
        else:
            root = args.copy.absolute()
            result = invoke([detached(args.program), "export", root])
        print("可读副本：", root / result["directory"] / "history.txt")
        return

    warnings.simplefilter("error", getpass.GetPassWarning)
    if args.action == "backup":
        _, info = original("check-home")
        print("将备份这里的所有好友和资料：", info["home"])
        password = getpass.getpass("设置备份密码：")
        if not password.strip():
            raise Failed("short")
        if password != getpass.getpass("再输入一次密码："):
            raise Failed("mismatch")
        _, saved = original("backup", home=info["home"], password=password)
        describe(saved["receipt"])
        print("备份文件：", saved["file"])
        return

    program = detached(args.program)
    path = args.file.absolute()
    password = getpass.getpass("输入这份备份的密码：")
    receipt = invoke([program, "inspect-backup", path], password=password)
    describe(receipt)
    if args.action == "inspect":
        return
    destination = args.new_directory.absolute()
    if os.path.lexists(destination):
        raise Failed("conflict")
    print("只在新目录恢复，不覆盖当前聊天或启动服务：", destination)
    if input("核对来源和摘要后，输入 Y 继续：").strip().upper() != "Y":
        return
    result = invoke([program, "restore-copy", destination], file=str(path), receipt=receipt, password=password)
    print("副本已核对。新身份：", result["summary"]["imported_home"])


NEXT = {
    "short": "请设置一个有效的备份密码。",
    "invalid": "请核对输入。创建备份时请使用足够长的密码。",
    "mismatch": "两次输入的密码不同，请重新设置。",
    "path": "请提供已核对过的本机程序的完整路径。",
    "terminal": "请从本机的私人终端运行，避免密码显示在屏幕上。",
    "busy": "另一项操作正在进行，请稍后再试。",
    "locked": "请先停止这台设备上的助手，再试一次。",
    "denied": "请核对密码、所在账户和备份来源。",
    "conflict": "目录已存在，请为副本选择一个全新的目录。",
    "stale": "这份备份已更改，请重新核对来源和摘要。",
    "content": "请核对文件是否完整，并使用创建备份时对应的版本。",
    "budget": "资料超出容量，请保留原件，核对可导出的范围。",
    "unconfirmed": "没有收到完整结果。请先核对输出位置，保留原件和已有副本。",
}
NEXT["STOP_REQUIRED"] = NEXT["locked"]


def main():
    parser = argparse.ArgumentParser(description="本机备份与独立恢复")
    actions = parser.add_subparsers(dest="action", required=True)
    actions.add_parser("backup")
    for action in ("inspect", "restore", "export"):
        command = actions.add_parser(action)
        command.add_argument("--program", type=Path, help="独立核对副本时使用的同版可信宿主")
        if action == "export":
            command.add_argument("--copy", type=Path)
        else:
            command.add_argument("file", type=Path)
        if action == "restore":
            command.add_argument("new_directory", type=Path)
    try:
        perform(parser.parse_args())
        return 0
    except (getpass.GetPassWarning, KeyboardInterrupt, EOFError):
        print("输入已取消。请在可隐藏密码的终端操作。", file=sys.stderr)
    except (Failed, OSError, ValueError, KeyError) as exc:
        print(NEXT.get(str(exc), "未能完成，请保留原件并检查程序、账户、存储空间和文件位置。"), file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
