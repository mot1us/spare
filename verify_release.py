"""Validate a candidate without executing anything from the payload."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
PACKAGE = "io.github.mot1us.spare"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify(directory, tag):
    require(re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag), "Invalid version tag")
    apk = directory / "spare.apk"
    for name in ("spare.apk", "update.json", "SHA256SUMS"):
        path = directory / name
        require(path.is_file() and not path.is_symlink(), "Expected regular release file")
    require(0 < apk.stat().st_size <= 256 * 1024 * 1024, "Invalid APK size")
    require((directory / "update.json").stat().st_size <= 16384, "Manifest too large")
    manifest = json.loads((directory / "update.json").read_bytes())
    code = manifest.get("versionCode")
    require(type(code) is int and 0 < code <= 2_100_000_000, "Invalid Android version")
    sha = hashlib.sha256(apk.read_bytes()).hexdigest()
    require(manifest == {
        "versionName": tag[1:], "versionCode": code,
        "apkUrl": f"https://github.com/mot1us/spare/releases/download/{tag}/spare.apk",
        "sha256": sha,
    }, "Unexpected release manifest or checksum")
    require((directory / "SHA256SUMS").read_text().split() == [sha, "spare.apk"], "Invalid checksums")
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "35.0.0"
    certs = subprocess.check_output([tools / "apksigner", "verify", "--print-certs", apk], text=True)
    pins = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)$", certs, re.M)
    require(pins == [(ROOT / "release-certificate.sha256").read_text().strip()], "Unexpected signer")
    package = subprocess.check_output([tools / "aapt2", "dump", "badging", apk], text=True).splitlines()[0]
    require(package.startswith(f"package: name='{PACKAGE}' ") and f"versionCode='{code}'" in package
            and f"versionName='{tag[1:]}'" in package, "APK package or version mismatch")
    return code


if __name__ == "__main__":
    source, version = sys.argv[1:]
    print(verify(Path(source), version))
