# Spare for Android TV

**A small, fast IPTV player for Android TV, built for finding a game and watching it.**

Bring your own playlist (M3U link or Xtream Codes login) or media server. Spare includes no channels or subscriptions. It has no ads and no Spare account.

[**Download Spare for Android TV**](https://github.com/mot1us/spare/releases/latest/download/spare.apk) · [Release notes and checksums](https://github.com/mot1us/spare/releases/latest)

## What it does

- **Sports:** finds live games in your guide and plays them with one press of OK. Replays and start-from-the-beginning appear when your provider or Library has them, and you can hide scores.
- **Live TV:** a fast guide with favorites, search, catch-up and rewind where your provider supports it.
- **Library:** your provider’s movies and series, plus Jellyfin, AIOStreams, Plex, Emby and Silo servers.

## Install

1. Install **Downloader** by AFTVnews on the TV and enter **3192623**. Alternatively, open the download link above.
2. If Android asks, allow installation from Downloader, then select **Install**.
3. Open Spare and add your playlist or media server.

**Already using Spare?** Open **Settings → Updates**. Install over the existing app to keep your playlists, accounts and settings. A TV that missed several releases can go straight to the latest one.

Spare is in beta. It’s tested on the onn 4K Pro and also runs on other onn models, including the base model.

## Verify a download

Releases include `spare.apk`, `SHA256SUMS` and a version-pinned `update.json` for the in-app updater. The Android package is `io.github.mot1us.spare`. You can compare the signer's SHA-256 fingerprint from `apksigner verify --print-certs spare.apk` to the [release certificate fingerprint](release-certificate.sha256).

GitHub’s automatic source archives here contain download support files and the [audio decoder rebuild kit](decoder/README.md). For Android TV, select **spare.apk**.

[Component notices](decoder/licenses/NOTICES.txt) · [Support Spare on Ko-fi](https://ko-fi.com/mot1us)
