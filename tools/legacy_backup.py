#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Export the debuggable Music Stereo edition for its first signed release."""
import argparse
import hashlib
import os
import posixpath
import re
import shutil
import subprocess
import tarfile
import zipfile
from pathlib import Path, PurePosixPath

PACKAGE = "com.varcain.guitarrackcraft.musicstereo"
HEADER = f"GRC-MIGRATION-1\n{PACKAGE}\n".encode()
FILES = {"vst_plugins", "presets", "hrtf_sofa", "ir_models", "neural_models", "aidax_models",
         "recordings", "installers", "wineprefix"}
PREFS = {"music", "audio_settings", "plugin_favorites", "model_favorites",
         "plugin_ui_preferences", "recent_presets", "renderer_preferences"}
PREFIX = re.compile(r"wineprefix_[ve][A-Za-z0-9_-]{1,100}\Z")


def allowed(name):
    parts = name.split("/")
    if len(parts) < 2 or any(not p or p in (".", "..") or "\\" in p or "\0" in p for p in parts):
        return False
    group, root = parts[:2]
    if group == "files":
        return root in FILES or bool(PREFIX.fullmatch(root))
    return group == "shared_prefs" and len(parts) == 2 and root in {p + ".xml" for p in PREFS}


def safe_link(name, target):
    if not name.startswith("files/wineprefix") or name.count("/") < 2:
        return None
    # The standard Wine z: drive is the only external link restored.
    if target == "/" and name.endswith("/dosdevices/z:") and name.split("/")[1].startswith("wineprefix"):
        return target
    if target.startswith("/"):
        roots = [f"/data/data/{PACKAGE}/", f"/data/user/0/{PACKAGE}/"]
        root = next((r for r in roots if target.startswith(r)), None)
        if root is None:
            return None
        target = posixpath.relpath(target[len(root):], posixpath.dirname(name))
    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
    if (allowed(resolved) or resolved.startswith("files/wine/")) and "\\" not in target and "\0" not in target:
        return target
    return None


def convert(source, partial):
    skipped = 0
    with tarfile.open(fileobj=source, mode="r|*") as tar, zipfile.ZipFile(partial, "x", zipfile.ZIP_STORED) as target:
        target.writestr("GRC-MIGRATION", HEADER)
        for entry in tar:
            name = entry.name.removeprefix("./").rstrip("/")
            if not allowed(name):
                continue
            if entry.isdir():
                target.writestr(name.rstrip("/") + "/", b"")
            elif entry.issym():
                link = safe_link(name, entry.linkname)
                if link is not None:
                    target.writestr("links/" + name, link.encode())
                else:
                    skipped += 1
            elif entry.isfile():
                with tar.extractfile(entry) as inp, target.open(name, "w", force_zip64=True) as out:
                    shutil.copyfileobj(inp, out, 256 * 1024)
            else:
                skipped += 1
    return skipped


def verify(path):
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        if not names or names[0] != "GRC-MIGRATION" or z.read(names[0]) != HEADER or z.testzip():
            raise ValueError("Migration ZIP verification failed")
        if len(names) != len(set(names)):
            raise ValueError("Duplicate migration entries")
        user_data = [n.removeprefix("links/").rstrip("/") for n in names[1:]]
        if not user_data or not all(allowed(n) for n in user_data):
            raise ValueError("Archive contains no user data or unexpected paths")
        recovered = sorted({"/".join(PurePosixPath(n).parts[:2]) for n in user_data})
    with path.open("rb") as f:
        digest = hashlib.file_digest(f, "sha256").hexdigest()
    print("Verified ZIP:", len(user_data), "entries,", path.stat().st_size, "bytes")
    print("Data categories:", ", ".join(recovered))
    print("SHA-256:", digest)


def backup(args):
    if args.output.exists():
        raise ValueError("Choose a different filename. Existing backups are preserved.")
    adb = [str(args.adb)] + (["-s", args.serial] if args.serial else [])
    user = subprocess.check_output(adb + ["shell", "am", "get-current-user"], text=True).strip()
    if user != "0":
        raise ValueError("The current archive format supports the primary Android user only")
    if subprocess.run(adb + ["shell", "pidof", PACKAGE], capture_output=True, text=True).stdout.strip():
        raise ValueError("Stop Music Stereo from Android Settings before exporting")
    cmd = adb + ["exec-out", "run-as", PACKAGE]
    subprocess.run(cmd + ["true"], check=True)
    roots = []
    for parent in ("files", "shared_prefs"):
        result = subprocess.run(cmd + ["ls", "-1", parent], capture_output=True, text=True)
        if result.returncode:
            continue
        roots.extend(f"{parent}/{name}" for name in result.stdout.splitlines() if allowed(f"{parent}/{name}"))
    if not roots:
        raise ValueError("No Music Stereo data found. Check the installed package.")
    partial = args.output.with_name(args.output.name + ".part")
    if partial.exists():
        raise ValueError("A previous partial backup already exists. Choose a new output filename.")
    try:
        with subprocess.Popen(cmd + ["tar", "-cf", "-", *roots], stdout=subprocess.PIPE) as proc:
            skipped = convert(proc.stdout, partial)
            if proc.wait() != 0:
                raise RuntimeError("ADB tar export did not finish")
        verify(partial)
        if os.name == "nt":
            partial.rename(args.output)  # Windows rename is exclusive.
        else:
            os.link(partial, args.output)
            partial.unlink()
        print("Saved verified backup. External links or unsupported file types skipped:", skipped)
    except BaseException:
        partial.unlink(missing_ok=True)
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--adb", type=Path, default=Path("adb.exe" if os.name == "nt" else "adb"))
    parser.add_argument("--serial")
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()
    if args.verify:
        verify(args.output)
    else:
        backup(args)


if __name__ == "__main__":
    main()
