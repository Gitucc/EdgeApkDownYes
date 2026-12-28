# SPDX-License-Identifier: GPL-3.0-or-later

import glob
import os
import re
import subprocess
import sys
import tempfile
import zipfile


def find_apk() -> str:
    if len(sys.argv) > 1:
        return sys.argv[1]
    apks = sorted(glob.glob("app/build/outputs/apk/release/app-release*.apk"))
    assert apks, "No release APK found"
    return apks[0]


def main() -> None:
    apk = find_apk()
    assert os.path.isfile(apk), f"APK not found: {apk}"

    suffix = ".exe" if os.name == "nt" else ""
    bt = os.path.join(os.environ["ANDROID_HOME"], "build-tools", "37.0.0")
    aapt2 = os.path.join(bt, f"aapt2{suffix}")
    dexdump = os.path.join(bt, f"dexdump{suffix}")

    raw = open(apk, "rb").read()
    assert b"\x53\x44\x4b\x50" not in raw, "Unexpected DEPENDENCY_INFO_BLOCK in APK"

    with zipfile.ZipFile(apk) as zf:
        prop = dict(
            line.split("=", 1)
            for line in zf.read("META-INF/xposed/module.prop").decode("utf-8").splitlines()
            if "=" in line
        )
        assert prop.get("minApiVersion") == "102", prop
        assert prop.get("staticScope") == "true", prop
        assert prop.get("autoHotReload") == "true", prop

        scope = [
            line.strip()
            for line in zf.read("META-INF/xposed/scope.list").decode("utf-8").splitlines()
            if line.strip()
        ]
        assert scope, "scope.list is empty"

        java_init = zf.read("META-INF/xposed/java_init.list").decode("utf-8").strip()
        assert java_init, "java_init.list is empty"
        expected_desc = "L" + java_init.replace(".", "/") + ";"

        with tempfile.TemporaryDirectory() as td:
            dex_path = os.path.join(td, "classes.dex")
            with open(dex_path, "wb") as f:
                f.write(zf.read("classes.dex"))
            dump = subprocess.run(
                [dexdump, "-f", dex_path],
                capture_output=True,
                text=True,
                check=True,
            ).stdout
            matched = False
            for block in dump.split("Class descriptor  : ")[1:]:
                desc = block.split("'", 2)[1]
                if desc == expected_desc:
                    assert "Lio/github/libxposed/api/XposedModule;" in block, block[:400]
                    matched = True
                    break
            assert matched, f"Entry class {expected_desc} not found in classes.dex"

    manifest = subprocess.run(
        [aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", apk],
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    for forbidden in ("uses-permission", "activity", "service", "receiver", "provider"):
        assert re.search(rf"E:\s+{forbidden}\b", manifest) is None, (
            f"Unexpected {forbidden} in manifest"
        )

    resources = subprocess.run(
        [aapt2, "dump", "resources", apk],
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    assert "mipmap/ic_launcher" in resources, "Missing mipmap/ic_launcher"
    assert "drawable/ic_launcher_foreground" in resources, "Missing drawable/ic_launcher_foreground"

    print(f"Verified {apk}: size={len(raw)}, scope={len(scope)}, entry={expected_desc}")


if __name__ == "__main__":
    main()
