# Spare

**A small, fast IPTV player for Android TV, built for finding a game and watching it.**

Bring your own playlist (M3U link or Xtream Codes login). Spare shows the games that are live right now, finds each one in your playlist, and plays it with one press of OK. It also has a full live TV guide and your provider's movies and series.

Free and open source (MIT). No ads, no accounts, no tracking. Spare includes no channels or subscriptions. If it's useful to you, you can [support it on Ko-fi](https://ko-fi.com/mot1us).

## Install

On your Android TV or Google TV:

1. Install **Downloader** by AFTVnews from the Play Store.
2. Open Downloader and enter the code **3192623**.
3. Install Spare when Downloader asks. Android may first ask you to let Downloader install apps; allow it.

The code always downloads the newest release. In a browser, this link does the same: `https://github.com/mot1us/spare/releases/latest/download/spare.apk`

After that, Spare updates itself. New versions appear under **Settings → Updates**.

## Set up

1. Open Spare and scan the QR code with your phone. Enter your M3U link or Xtream login on the phone, or type it with the remote instead.
2. Pick your sports, a look, and how the guide works. You can change all of it later in Settings.
3. Open **Sports** and press OK on a game.

## How it works

- **Your playlist** gives Spare its channels, the programme guide, movies and series. You can also add a separate guide link: Spare uses it for the channels it lists and your provider's guide for the rest. Spare updates the channel list once a day and the guide every 6 hours in the background, so renamed and new categories show up on their own; Settings › Playlists changes the schedule per playlist.
- **Sports** gets schedules and scores from ESPN's public scoreboards. For each game, Spare looks for channels whose guide listing or name mentions that game, and ranks them. It never guesses: a channel with no such evidence isn't offered. Spare does this in the background, so when you open Sports the cards already know their streams.
- **Movies and Series** include your IPTV catalog and an optional Jellyfin server. Under **Settings → Servers**, enter your server address or AIOStreams Jellyfin endpoint and approve Quick Connect. Choose **All sources** to browse together or select a playlist or server. A title’s **Versions** button lets you choose where it plays. Server Favorites and the TV’s Watchlist have their own rows on Home.
- **Privacy:** Spare connects only to your provider and the guide and poster addresses your playlist lists, your guide link if you add one, ESPN for scores and team logos, and GitHub for updates. Your logins and saved data are encrypted on the TV.
- **Phone setup** runs a small form on the TV itself. Your phone talks to the TV over your home network, not through a server.
- **Updates** come from this repository's GitHub releases. Spare installs an update only if it is signed with the same key as the copy you have.

## What it does

**Sports**
- **Live now:** every live game in your leagues on one screen, plus golf, tennis, racing and fights found in your guide.
- **My teams:** your teams' games on now, recent results and what's next.
- **Leagues:** NFL (with RedZone), MLB, NBA, NHL, Premier League, MLS, Champions League, UFC, PFL, and college football, basketball and baseball. More can be turned on in Settings: La Liga, Serie A, Bundesliga, Ligue 1, Liga MX, Europa League, EFL Championship, NWSL, WNBA, PWHL, CFL, UFL and AFL, rugby (Six Nations, Premiership, Top 14, URC, Champions Cup, Super Rugby, Rugby Championship, Rugby World Cup, NRL), FA Cup, Eredivisie, Primeira Liga, Süper Lig, Saudi Pro League, Brasileirão, Liga Profesional, A-League and the NBL, plus races and tournaments: Formula 1, IndyCar, NASCAR Cup, PGA Tour, LPGA, DP World Tour, ATP and WTA tennis, each card showing the leaders or who won.
- **Mix leagues:** hold OK on a league to add it, so Today and the calendar show several together.
- Reminders, spoiler-free scores, a score delay to match your stream, and replays when your provider keeps them.

**Live TV**
- A fast guide with categories, favorites, local channels and search. Search listens on entry when the TV supports speech recognition and you grant microphone access. Switch off **Start voice search automatically** under **Settings → Guide → Search** to use the Voice button instead.
- Hold Left while watching to see the channel's programmes, with catch-up shows marked so you can replay them. Press Left again to browse the other channels of your category the same way.
- Frame-rate matching, audio tracks, subtitles, and Multiview with two or four channels at once.

**Movies and Series**
- Your provider's library, with ratings, Watchlist, Continue watching and Up next.
- A movie your provider lists in several versions shows once, and Spare plays the best one your TV supports (for example 4K or Dolby Vision).

**Small**
- About 4 MB, a native Android TV app with no web views, so it stays quick on budget streaming sticks.

## Remote basics

| Where | Button | Does |
| --- | --- | --- |
| Watching | Up / Down | Change channel |
| Watching | OK | Details, recent channels and actions (including Multiview) |
| Watching | Hold Down (Hold Up if the games bar is at the top) | Open the Sports games bar |
| Watching a game from Sports | Hold Up / Hold Down | Open the games bar at the top / bottom |
| Watching | Left | Last channel |
| Watching | Hold Left | This channel's programmes and catch-up; Left again for the category's other channels |
| Watching | Back | Open the guide |
| Sports | OK on a game | Play it |
| Sports | Hold OK | Choose a stream, set a reminder (on a league: add it to the list) |
| Watching a game from Sports | Up / Down, Channel + / − | Next or previous game |
| Watching a game from Sports | OK | Details and other streams for this game |
| Guide | Hold OK | Add or remove a favorite |
| Guide | Hold Up / Down | Scroll faster (Settings › Guide › Fast scrolling turns it off) |
| Guide, Sports, Library | Left at the edge | Main menu (Search, Guide, Sports, Library, Settings) |
| Watching, Guide | Menu | Settings |

## More

[Changelog](CHANGELOG.md) · [How Spare is built](docs/README.md) · [Building and testing](docs/TESTING.md) · [Releasing](docs/RELEASING.md) · [Security](SECURITY.md)

Spare is in beta and is tested on the onn 4K Pro.
