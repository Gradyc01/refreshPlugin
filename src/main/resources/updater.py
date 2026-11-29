#!/usr/bin/env python3
"""
AscensionRefresh updater.

Started (detached) by the plugin right before it shuts the server down.
1. waits for the Minecraft server process to exit (so jars are no longer locked)
2. backs up each target jar, then swaps in the staged file
3. starts the server again (restart_mode = "spawn")

Usage: updater.py <manifest.json>      Log: updater.log next to the manifest.
"""
import datetime
import json
import os
import shutil
import subprocess
import sys
import time


def pid_exited(pid):
    """True if the process is gone (zombies count as gone)."""
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return True
    except PermissionError:
        return False
    try:
        with open("/proc/%d/stat" % pid) as f:
            return f.read().rsplit(")", 1)[1].split()[0] == "Z"
    except (OSError, IndexError):
        return False


def wait_for_exit(pid, timeout):
    if os.name == "nt":
        import ctypes
        k32 = ctypes.windll.kernel32
        handle = k32.OpenProcess(0x00100000, False, pid)  # SYNCHRONIZE
        if not handle:
            return True  # already gone
        try:
            return k32.WaitForSingleObject(handle, int(timeout * 1000)) == 0
        finally:
            k32.CloseHandle(handle)
    deadline = time.time() + timeout
    while time.time() < deadline:
        if pid_exited(pid):
            return True
        time.sleep(0.5)
    return False


def swap(staged, target, attempts=15):
    """Copy next to the target, then atomically replace (retries cover AV scanners / slow handle release)."""
    tmp = target + ".refresh-new"
    shutil.copyfile(staged, tmp)
    last = None
    for _ in range(attempts):
        try:
            os.replace(tmp, target)
            return
        except OSError as e:
            last = e
            time.sleep(1)
    try:
        os.remove(tmp)
    except OSError:
        pass
    raise last


def start_server(m, log):
    kwargs = {"cwd": m["working_dir"]}
    if os.name == "nt":
        kwargs["creationflags"] = subprocess.CREATE_NEW_CONSOLE | subprocess.CREATE_NEW_PROCESS_GROUP
    else:
        kwargs.update(start_new_session=True, stdin=subprocess.DEVNULL,
                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if m.get("start_command"):
        log("Starting server: %s" % m["start_command"])
        subprocess.Popen(m["start_command"], shell=True, **kwargs)
    elif m.get("start_argv"):
        log("Starting server: %s" % " ".join(m["start_argv"]))
        subprocess.Popen(m["start_argv"], **kwargs)
    else:
        log("No start command in manifest; not restarting.")


def prune_backups(root, keep=5):
    if not os.path.isdir(root):
        return
    for old in sorted(os.listdir(root))[:-keep]:
        shutil.rmtree(os.path.join(root, old), ignore_errors=True)


def main():
    manifest_path = os.path.abspath(sys.argv[1])
    work = os.path.dirname(manifest_path)
    with open(manifest_path, encoding="utf-8") as f:
        m = json.load(f)

    logf = open(os.path.join(work, "updater.log"), "a", encoding="utf-8", buffering=1)

    def log(msg):
        logf.write("[%s] %s\n" % (datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"), msg))

    if os.name != "nt":
        try:
            os.setsid()  # survive the terminal/session that launched the server
        except OSError:
            pass

    log("Updater started; waiting for server pid %s to exit..." % m["pid"])
    if not wait_for_exit(m["pid"], m.get("wait_timeout", 180)):
        log("Server did not exit in time. Aborting WITHOUT changes and WITHOUT restart.")
        return 1
    time.sleep(1.5)  # let the OS release file handles

    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    backup_root = os.path.join(work, "backups")
    backup_dir = os.path.join(backup_root, stamp)
    ok = failed = 0
    for i, e in enumerate(m["entries"]):
        staged, target = e["staged"], e["target"]
        try:
            if os.path.isfile(target):
                os.makedirs(backup_dir, exist_ok=True)
                shutil.copy2(target, os.path.join(backup_dir, "%d_%s" % (i, os.path.basename(target))))
            swap(staged, target)
            ok += 1
            log("Updated %s" % target)
        except Exception as ex:  # keep going; old file stays in place on failure
            failed += 1
            log("FAILED %s: %s" % (target, ex))
    log("Swap finished: %d updated, %d failed. Backups: %s" % (ok, failed, backup_dir))

    shutil.rmtree(m.get("staging_dir", ""), ignore_errors=True)
    prune_backups(backup_root)

    if m.get("restart_mode", "spawn") == "spawn":
        try:
            start_server(m, log)
        except Exception as ex:
            log("Could not start the server: %s" % ex)
            return 2
    else:
        log("restart_mode=none: not starting the server.")
    log("Updater done.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
