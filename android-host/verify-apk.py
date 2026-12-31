"""Check the signed native host before exporting it. Run from the repository root."""
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile


def check(condition, reason):
    if not condition:
        raise SystemExit(reason)


def tool(command, *args):
    return subprocess.check_output([tools / command, *args], text=True)


tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / os.getenv("BUILD_TOOLS_VERSION", "36.0.0")
build = Path("android-host/app/build")
apk = build / "outputs/apk/release/app-release.apk"
output = Path(sys.argv[1])
signature = tool("apksigner", "verify", "--verbose", "--print-certs", apk)
for scheme in ("v1", "v2"):
    check(re.search(f"Verified using {scheme} scheme .*: true", signature), f"Missing {scheme} signature")
expected = os.getenv("EXPECTED_SIGNER_SHA256")
if expected:
    check(f"Signer #1 certificate SHA-256 digest: {expected}" in signature.splitlines(), "Unexpected signing certificate")
tool("zipalign", "-c", "4", apk)
info = tool("aapt", "dump", "badging", apk)
package_name = os.getenv("RUD_ANDROID_PACKAGE_NAME", "com.carriez.flutter_hbb")
app_name = os.getenv("RUD_ANDROID_APP_NAME", "RustDesk")
apk_name = os.getenv("RUD_ANDROID_APK_NAME", "rustdesk")
check(f"application-label:'{app_name}'" in info.splitlines(), "Unexpected application label")
package = re.search(rf"name='{re.escape(package_name)}' versionCode='(\d+)' versionName='([\w.\-]+)'", info)
check(package and "native-code: 'arm64-v8a'" in info, "Unexpected package or ABI")
code, version = package.groups()
manifest = tool("aapt", "dump", "xmltree", apk, "AndroidManifest.xml")
for component in (".MainService", ".InputService", ".BootReceiver", "FOREGROUND_SERVICE_MEDIA_PROJECTION"):
    check(component in manifest, f"Missing {component}")

with zipfile.ZipFile(apk) as archive:
    native = {name for name in archive.namelist() if name.startswith("lib/")}
    check(native == {"lib/arm64-v8a/librustdesk.so", "lib/arm64-v8a/libc++_shared.so"}, "Unexpected native libraries")
    check(not any("flutter_assets" in name for name in archive.namelist()), "Unexpected Flutter assets")
    core = archive.read("lib/arm64-v8a/librustdesk.so")
    check(core == (build / "native/arm64-v8a/librustdesk.so").read_bytes(), "Stale native library")
    check(os.environ["RUD_CFG_URL"].encode() in core, "Wrong provisioning configuration")
    check(b"wire_session_" not in core, "Unexpected outgoing session bindings")
    ffi = Path("flutter/android/app/src/main/kotlin/ffi.kt").read_text()
    for name in re.findall(r"external fun (\w+)", ffi):
        check(f"Java_ffi_FFI_{name}".encode() in core, f"Missing JNI method {name}")

output.mkdir(parents=True, exist_ok=False)
target = output / f"{apk_name}-host-{version}-arm64-v8a.apk"
shutil.copyfile(apk, target)
shutil.copyfile(build / "outputs/mapping/release/mapping.txt", output / "mapping.txt")
digest = hashlib.sha256(target.read_bytes()).hexdigest()
(output / "SHA256SUMS").write_text(f"{digest}  {target.name}\n")
print(f"Verified {app_name} Host {version} ({code}), ARM64, v1/v2, JNI, {target.stat().st_size:,} bytes")
