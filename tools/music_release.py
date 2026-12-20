#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Publish metadata and exact deltas from up to three previous stable releases."""
import argparse
import json
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

from apk_delta import apply, digest, generate

PACKAGE = "com.varcain.guitarrackcraft.musicstereo"
MANIFEST = "music-update.json"


def certificate_fingerprint(result):
    # Older apksigner emits "Signer #1 ..."; newer builds label signatures
    # by APK signing scheme. Require one identity across every reported scheme.
    signers = {value.lower() for value in re.findall(
        r"^(?:Signer #\d+|V\d+(?:\.\d+)? Signer(?: #\d+)?):? certificate SHA-256 digest:\s+([a-fA-F0-9]{64})$",
        result, re.MULTILINE)}
    if len(signers) != 1:
        raise ValueError("expected exactly one verified APK signer")
    return signers.pop()


def info(file, signer_tool):
    result = subprocess.check_output([signer_tool, "verify", "--print-certs", str(file)], text=True)
    return certificate_fingerprint(result)


def apk_version(file, aapt):
    result = subprocess.check_output([aapt, "dump", "badging", str(file)], text=True)
    found = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", result, re.MULTILINE)
    if found is None:
        raise ValueError("APK package/version metadata unavailable")
    name, code, version = found.groups()
    return name, int(code), version


def asset(path):
    return {"name": path.name, "bytes": path.stat().st_size, "sha256": digest(path).hex()}


def prepare(args):
    new, out = args.apk, args.output
    out.mkdir(parents=True, exist_ok=False)
    pinned = args.cert.lower()
    if not re.fullmatch("[a-f0-9]{64}", pinned) or info(new, args.apksigner) != pinned:
        raise ValueError("APK signer differs from MUSIC_UPDATE_CERT_SHA256")
    if apk_version(new, args.aapt) != (PACKAGE, args.code, args.name) or not 100 < args.code <= 2_100_000_000:
        raise ValueError("APK identity/version does not match release configuration")
    full = out / f"music-{args.code}.apk"
    shutil.copyfile(new, full)
    manifest = {"schema": 1, "package": PACKAGE, "versionCode": args.code,
                "versionName": args.name, "signerSha256": pinned, "full": asset(full), "deltas": []}

    tags = json.loads(subprocess.check_output(["gh", "release", "list", "--limit", "100", "--json",
                                             "tagName,isDraft"], text=True))
    tag = f"music-v{args.name}"
    if any(row["tagName"] == tag for row in tags):
        raise ValueError("release tag already published or staged")
    old_tags = [r["tagName"] for r in tags
                if re.fullmatch(r"music-v\d+\.\d+\.\d+", r["tagName"]) and not r["isDraft"]][:3]
    for old_tag in old_tags:
        with tempfile.TemporaryDirectory() as directory:
            old_dir = Path(directory)
            def download(pattern):
                subprocess.run(["gh", "release", "download", old_tag, "--pattern", pattern,
                                "--dir", directory], check=True)
                return old_dir / pattern
            old_meta = json.loads(download(MANIFEST).read_text(encoding="utf-8"))
            old_code = int(old_meta["versionCode"])
            if (old_meta["package"] != PACKAGE or old_meta["signerSha256"] != pinned or old_code >= args.code
                    or old_meta["full"]["name"] != f"music-{old_code}.apk"):
                raise ValueError("previous release package, signer or versionCode is incompatible")
            old = download(old_meta["full"]["name"])
            identity, code, _ = apk_version(old, args.aapt)
            if info(old, args.apksigner) != pinned or asset(old) != old_meta["full"] or (identity, code) != (PACKAGE, old_code):
                raise ValueError("previous release failed verification")
            delta = out / f"music-{old_code}-to-{args.code}.grcdelta"
            report = generate(old, full, delta)
            if report["patchBytes"] < report["newBytes"]:
                restored = old_dir / "restored.apk"
                apply(old, delta, restored)
                if info(restored, args.apksigner) != pinned:
                    raise ValueError("reconstructed APK failed signature verification")
                manifest["deltas"].append({"baseVersionCode": old_code,
                                           "baseSha256": report["baseSha256"], **asset(delta)})
            else:
                delta.unlink()
            print(json.dumps(report, indent=2))
    (out / MANIFEST).write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--code", type=int, required=True)
    parser.add_argument("--name", required=True)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--apksigner", required=True)
    parser.add_argument("--aapt", required=True)
    prepare(parser.parse_args())
