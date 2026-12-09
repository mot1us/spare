# Spare for Android TV

Use your own TV provider or Jellyfin-compatible library, including AIOStreams. Spare includes no channels or subscriptions. It has no ads or Spare account.

[**Download Spare for Android TV**](https://github.com/mot1us/spare/releases/latest/download/spare.apk) · [Release notes and checksums](https://github.com/mot1us/spare/releases/latest)

### Already using Spare?

Open **Settings → Updates** and check for updates. Accept Android’s installation prompt when it appears. Keep the existing app installed to preserve playlists, accounts and settings. A TV that missed several releases can go straight to the latest stable build.

### First install

1. Install Downloader by AFTVnews on the TV and enter **3192623**. Alternatively, open the APK download above.
2. Allow installation from Downloader if Android asks, then select **Install**.
3. Open Spare and add your own playlist or media server in Settings.

### Verify a download

Releases include `spare.apk`, `SHA256SUMS` and a version-pinned `update.json` for the in-app updater. The Android package is `io.github.mot1us.spare`. You can compare the signer's SHA-256 fingerprint from `apksigner verify --print-certs spare.apk` to the [release certificate fingerprint](release-certificate.sha256).

GitHub’s automatic source archives here contain download support files and the [audio decoder rebuild kit](decoder/README.md). For Android TV, select **spare.apk**.

[Component notices](decoder/licenses/NOTICES.txt) · [Support Spare on Ko-fi](https://ko-fi.com/mot1us)
