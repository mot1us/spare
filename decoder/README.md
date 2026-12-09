# Rebuild the audio decoder

Spare uses the FFmpeg n6.0.1 audio decoders for DTS, Dolby TrueHD and MLP. This folder contains the corresponding upstream source at commit `c41ff724ede7da657762d61097e26fac296c53bf`, Spare’s FFmpeg build options and the AndroidX Media3 1.11.1 JNI bridge including its size optimizations. The APK contains the rest of the player in compiled form. The FFmpeg libraries are linked into the replaceable `libffmpegJNI.so` file.

See the [LGPL 2.1](licenses/LGPL-2.1.txt), [Apache 2.0](licenses/Apache-2.0.txt), [MIT](licenses/MIT.txt) and [component notices](licenses/NOTICES.txt). The build enables no GPL or non-free FFmpeg components. The source archive contains the entire unmodified upstream tree, including files that are disabled in the build.

## Build on macOS or Linux

Install the Android SDK with NDK 27.2.12479018, CMake 3.22.1 and Build Tools 35.0.0. Set `ANDROID_HOME` to that SDK. Run these commands from this folder in a fresh checkout.

```sh
# Optional, to modify FFmpeg before building
tar -xzf ffmpeg-n6.0.1.tar.gz -C jni
# Edit jni/ffmpeg or jni/ffmpeg_jni.cc as desired.
bash build.sh
```

If the source directory is absent the script checks and extracts the archive first. It keeps edits across builds. Each ABI gets its own `build/<abi>/libffmpegJNI.so`.

## Use a modified build

Download the [signed Spare APK](https://github.com/mot1us/spare/releases/latest/download/spare.apk) as `spare.apk`. Run the replacement script below to copy the three rebuilt libraries into a separate aligned package. Use a **personal test key** with Android’s apksigner for that package and an isolated test emulator. The official key stays with the publisher. Android cannot install a personally signed build over the official app or vice versa. Keep the official installation intact on your regular TV.

```sh
bash replace.sh spare.apk
tools="$ANDROID_HOME/build-tools/35.0.0"
"$tools/apksigner" sign --ks /path/to/your-test-key.jks --out modified.apk build/aligned.apk
"$tools/apksigner" verify modified.apk
adb -s emulator-5554 install modified.apk
```

Replace the example serial with your own isolated emulator’s serial. You may modify the decoder and debug those changes under the applicable licenses. No Spare source checkout, access token, or publisher key is required.
