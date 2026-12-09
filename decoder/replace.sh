#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_HOME:?Set ANDROID_HOME}"
: "${1:?Pass the path to a signed Spare APK}"
mkdir -p build
python3 - "$1" <<'PY'
from pathlib import Path
import sys, zipfile
name = 'libffmpegJNI.so'
with zipfile.ZipFile(sys.argv[1]) as source, zipfile.ZipFile('build/unsigned.apk', 'w') as target:
    seen = set()
    for item in source.infolist():
        path = item.filename
        if path.startswith('META-INF/') and path.upper().endswith(('.RSA', '.DSA', '.EC', '.SF', '/MANIFEST.MF')):
            continue
        if path.startswith('lib/') and path.endswith('/' + name):
            _, abi, leaf = path.split('/')
            if abi not in ('armeabi-v7a','arm64-v8a','x86_64'):
                raise ValueError('Unexpected ABI')
            seen.add(abi)
            data = Path('build', abi, leaf).read_bytes()
        else:
            data = source.read(item)
        target.writestr(item, data)
    if not seen:
        raise ValueError('No decoder in this package')
PY
"$ANDROID_HOME/build-tools/35.0.0/zipalign" -f -P 16 4 build/unsigned.apk build/aligned.apk
"$ANDROID_HOME/build-tools/35.0.0/zipalign" -c -P 16 4 build/aligned.apk
