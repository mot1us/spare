# Spare downloads

## 1.15.11 — 2027-01-01

- Keep the same live controls on screen when you rewind a live channel, instead of switching to the movie controls. The timeline shows the time you are watching and how far behind live it is.
- Add Go live and Pause beside Guide while you are behind live. Left and Right skip, and Up and Down still change channel.
- Start a rewind on the minute shown. Most providers can only start on a whole minute, and Spare used to download up to a minute of video first to reach an exact second.
- Keep the last picture on screen while the earlier part opens, instead of a black screen.
- Use the same live controls for From start on a Sports game. Back still returns to the game cards.
- Run from one part of the provider's archive into the next without a stop when you rewind only a few minutes.
- Open the guide on the channel you are watching while it is rewound, and move through the guide with Back instead of jumping to live.

## 1.15.10 — 2026-12-31

- Open the guide on the channel that failed when you choose Guide on its error message, instead of where the guide was last left.
- Add a Pick teams button to an empty My games page.
- Call the first Sports tab Latest when one league is chosen, because it also lists the past week. Give Sports one background to the screen’s edges, space the selected tab’s dot from its name and shorten the calendar’s hints.
- Keep more of the top of wide Library artwork, so fewer heads are cut off.
- Show only whole file details beside Play in Library. Details that don’t fit move to the two-line text after the buttons.
- Use the name games bar everywhere for what was also called the sports overlay, and call a server’s playlists Library playlists in Settings.
- Set What’s new and About Spare as short lines under headings.

## 1.15.9 — 2026-12-31

- Name the channel that failed, clear the last channel’s picture behind the message, and let Up, Down, Channel +/− and number keys move on from it. Playback errors no longer point to playlist settings.
- Hide a pinned games bar while no other game is live. It returns when one starts, and holding Down still opens it.
- Return to a movie’s own page after watching, then to wherever that page was opened from.
- Skip 10 seconds with Left and Right in movies and shows while the controls are hidden. Hold to move faster; OK plays or pauses.
- Add a title to Continue watching after about a minute of a long title, and finish it once only the credits are left. Leave out titles saved at their very end.
- Outline dark team logos that blended into their card or the games bar.
- Draw the guide’s current-time line behind programme titles, and leave out unknown quality instead of describing it as unverified.
- Name the show beside an episode’s title in the player, keep No replay on a finished game while Spare checks again, use a star for favorites everywhere and match Library and Autoplay names.

## 1.15.8 — 2026-12-31

- Rename Theme → Type → Guide text size to Guide & Library text, because it also changes text in Library.
- Suggest turning off a VPN’s ad blocker, such as NetShield, when a provider isn’t responding. It can block a provider while everything else works.
- Stop labelling playable episodes “File available” in Library. Cards and the episode page only say when there’s no file yet, and the New episode tag shows again.

## 1.15.7 — 2026-12-30

- Offer or auto play the next episode only after finding a file for it on a linked server or playlist.
- Show Skip intro at the lower left and Skip credits at the lower right for up to 10 seconds. OK skips; Back keeps watching.
- Say when a provider accepts connections but never answers. Spare sends the server a small request that doesn’t name a channel.
- Use Spare’s own look for messages, pop-ups, text fields and loading marks that still used Android’s. Saved multiview layouts open in the side panel, and long pages in Settings stay dark under the cursor.
- Stop checking for cancelled downloads when nothing is downloading, let idle worker threads close, and remove unused code.

## 1.15.6 — 2026-12-30

- Say when a playlist’s provider isn’t responding instead of suggesting another channel or stream format. Spare checks the server with a plain connection that doesn’t use a stream.
- Stop waiting for a second stream format, or jumping to the last channel on the same server, when that server can’t be reached.
- Play a failed live channel again when the internet returns or a VPN connects or disconnects.

## 1.15.5 — 2026-12-30

- Show each source’s files as soon as they arrive. A slow server no longer holds back a playlist copy or a linked Library, on the details page and in the player.
- Mark partial and unavailable sources in Versions. Retry checks only those sources and keeps the files already listed.
- Stop treating a failed add-on or server check as proof that a title has no file. A server that answers with no file does not offer Retry.
- Recheck a partial list after 20 seconds. Drop a source from the open list when it is removed from Search.

## 1.15.4 — 2026-12-30

- Show reported audio and subtitle languages beside Play and in Versions. Hold OK to compare file details even without an add-on formatter.
- Keep the current title’s audio and subtitle choices when switching copies, including while paused.
- Add optional automatic credits skipping and read paired Emby chapter markers. Keep scenes after the marked credits.

## 1.15.3 — 2026-12-30

- Choose audio in a side panel over the video. Back returns to the Audio button and More audio settings opens the full preferences.
- Support the Audio Track key on TV remotes. Keep the current file, series preferences and playback position when switching tracks.

## 1.15.2 — 2026-12-29

- Start connecting to alternate server addresses sooner during HTTPS Xtream setup. Keep the channel list and categories on the same working connection when possible.
- Show channel download progress and distinguish connection, HTTPS setup and response failures.

## 1.15.1 — 2026-12-28

- Retry interrupted Xtream and M3U channel downloads once without compression. Honor a configured Xtream backup when the primary server times out.
- Distinguish an interrupted connection from a partial download. Show Retry and Edit playlist when the first import fails and clear the loading message.

## 1.15.0 — 2026-12-26

- Add optional commercial audio controls for marked live TV breaks. Reduce volume to 20% or mute, with a remote action to restore sound early. Default is off.
- Update the sports replay test to exercise manual seeking with the current player controls.
- Show whether Spare has seen break markers on the current channel under Playback settings and diagnostics.

## 1.14.1 — 2026-12-24

- Put **Allow HTTP links** directly on each playlist’s settings page and point blocked streams there. New playlists default to on. Saved playlists keep their existing choice.

## 1.14.0 — 2026-12-23

- Set a preferred linked Library per series and keep progress with the Home profile. Try other files on that server before returning to Home.
- Move and hide rows directly on Library Home. Match daily episodes across numbering schemes when the air date is unambiguous.
- Optionally skip server-marked episode intros once. Rewinding lets you watch the intro.
- Open the highlighted season when a linked Library responds late. Prevent a crash when leaving a screen while Android frees poster views.
- Check Library connections and recent Home syncs with a shareable, redacted QR report. Reuse followed-show data and separate saved poster timings from downloads. Identify recent buffering and frame drops per Multiview pane.

## 1.13.0 — 2026-12-23

- Choose linked sources separately for Continue watching, Next up and New episodes. Include shows followed in the main Library when filtering linked releases.
- Keep good Home rows during temporary failures, resume idle availability checks and show file status alongside episode and Guide information.
- Let saved Library posters load in parallel on TVs with enough memory. Defer off-screen texture uploads while scrolling.

## 1.12.2 — 2026-12-22

- Tap to skip 5 seconds in catch-up, or hold to scan faster. Change the interval in Settings → Playback.
- Keep the selected second when reopening a minute-based archive and preserve pause during a skip.

## 1.12.1 — 2026-12-22

- Stack overlapping caption lines while keeping separately positioned speakers in place.
- Keep subtitles clear of the Guide grid, preview label and pinned sports scores.
- Keep Guide titles and times in separate cells when a channel sends overlapping listings.

## 1.12.0 — 2026-12-22

- Choose and arrange Home catalogs from linked servers per TV and profile. Optionally combine Continue watching, Next up and New episodes, including recently added Plex and Emby episodes.
- Check new AIOStreams episodes for files while Home is idle. Offer a Guide reminder or live channel on an exact episode match, with a files-only option.
- Offer matching versions from linked servers when the preferred episode has no file. Return from Versions without fetching the whole series again.
- Browse more actor credits across Libraries, show both supplied ratings on posters, and set resolution, HDR and audio preferences for autoplay.

## 1.11.1 — 2026-12-22

- Keep the selected movie or series in view while an actor’s posters load. Pace held arrows and respond immediately to direction changes.
- Keep Library artwork visible when holding OK to add or remove a favorite.
- Open Settings → Library & Search from the Library gear. Manage Home rows, server playlists and AIOStreams episode alerts there. Switches keep their position, and Back returns to the gear.

## 1.11.0 — 2026-12-22

- Open cast profiles from movies, series and Search. Browse the active Library’s biographies and credits, then return to the same person with Back.
- Choose saved media servers in Browse and keep the preferred Library on Home. Group matching editions across linked sources.
- Use the hold-Left channel and programme layout in Guide Catch-up. Replay TV lists favorite channels first.
- Smooth out remote scrolling in Versions, menus and programme lists. Align late and recycled poster rows with the left edge.
- Give held favorites immediate feedback on the card and a soft confirmation chime. Move optional IMDb and Rotten Tomatoes badges to the upper right and read named Plex scores.

## 1.10.1 — 2026-12-22

- Open Emby Collections as folders, keep the selected poster on Back and show recently added movies and shows for each eligible Emby library.
- Show the destination server during a Library switch and reveal Home when its first row is ready.
- Make Settings respond to direction changes faster and avoid rebuilding the full theme editor while scrolling past it.

## 1.10.0 — 2026-12-21

- Choose subtitles over the video from the playback controls or the CC key. See which channel, replay, movie, episode or series the choice affects.
- Filter Library versions by 4K, 1080p, HDR, English audio and subtitle availability while keeping the original file order. Pair DD and DD+ with the advertised tracks.
- Open Now Playing to inspect the selected file, picture, bitrate and active tracks. Show the reason and destination when automatic recovery changes copies.
- Check for movie progress from another TV before playback and protect newer positions from late Library responses.
- Drop unneeded queued artwork when cards move, reuse shared requests and start the next visible posters sooner.
- Identify the service and HTTP status when Emby or Silo sign-in is rate limited or unavailable.

## 1.9.1 — 2026-12-21

- Show the AIOStreams formatter’s name and description for the highlighted file in Library and during playback. Hold OK for a larger, scrollable view.
- Move between sources with Left and Right in All. Spare remembers the highlighted file in each source and identifies custom Plex server names.
- Keep the preferred marker on the correct file when technical labels match. Wrap long audio labels and let viewers inspect even one formatted result.

## 1.9.0 — 2026-12-21

- Find missing episodes of saved and in-progress shows while browsing Home. New episodes, Next up and Continue watching can show the matching Library and open the episode directly.
- Keep linked progress with its owning viewer, reuse recent episode lists and drop stale results after a profile change.
- Show playable sources in Versions with available picture and audio details. During playback, move left or right between sources and press OK to switch at the current position.

## 1.8.0 — 2026-12-21

- Fill gaps in a show's seasons with episodes from matching linked Libraries, then IPTV. Each episode keeps its own source and watch history.
- Label episodes from other sources and keep the selected card in place as more episodes arrive. Return to the same show after watching.
- Count distinct sources on Search cards, use consistent names in Versions and keep the selected file as results arrive.

## 1.7.1 — 2026-12-21

- Use the D-pad to move between recent channels, Rewind and live controls without tuning away. Channel buttons and full-screen Up and Down still change channels.
- Open a movie or series directly from Search. Check for an exact match in the preferred Library when a mixed search misses it.
- Match the AIOStreams app’s search request and use premiere dates when a release year is missing.
- Group versions by source, keeping the selected Library first and IPTV backups last. Each tab updates independently and holds its place as results arrive.
- Use the matched series to find the same season and episode on linked servers. Hold OK on an episode to compare versions.

## 1.7.0 — 2026-12-21

- Add configured Stremio links in Settings → Library & Search → Add-ons. Choose Home rows, search catalogs, details and playback sources for each viewer.
- Browse movies, genres, series and episodes in Library → Add-ons. Choose a direct HTTPS version and keep add-on favorites and resume points on this TV.
- Keep existing servers, searches, viewing reports and backup order separate from add-ons.
- Update Choose Library as slower servers answer, check the Plex title index when suggestions miss, and include other searchable Libraries ahead of IPTV in Versions.

## 1.6.3 — 2026-12-21

- Add server and playlist shortcuts to an empty Library. Returning from Settings restores the selected shortcut.
- Keep available rows during an outage, offer the viewer’s first enabled backup, and report primary recovery without switching servers.
- Prevent late Library loads from pulling focus away from the toolbar or side menu.

## 1.6.2 — 2026-12-21

- Keep focus on Browse when Library has no titles. Left opens the sidebar and Right returns to Browse with either dock setting.

## 1.6.1 — 2026-12-21

- Replace the Christmas fox with a still illustration of Charlie Brown, Snoopy and their little tree in the side menu. The header and theme preview now show the tree with its single red ornament.

## 1.6.0 — 2026-12-21

- Search by city or ZIP code as you type in Local & weather. See nearby TV cities with distances and playlist channel counts, then choose which ones to include in Guide → Local.
- Switch weather on or off without changing channels. Keep existing TV areas and the option to add distant stations manually.
- Match complete city names and states so stations from South Bend, Indiana no longer appear in Bend, Oregon. Refresh previously saved matches automatically.

## 1.5.3 — 2026-12-21

- Keep late starts above final scores in league and team views for 30 minutes after the listed start. Keep the scheduled card when a TV clock is slightly behind the live feed.
- Keep focus on the selected game when it goes live and RedZone moves to the front.

## 1.5.2 — 2026-12-21

- Open leagues directly beside Top games. Give each league’s live game or next start within an hour a spot near the front on busy days.
- Keep scheduled games visible when only older results or a followed team's schedule load. Recheck quiet scoreboards when opening a league.

## 1.5.1 — 2026-12-20

- Choose weather for a town outside the TV market from Local channels or Guide settings. Search offline and return to the channel region in one click.
- Show the reporting station, approximate distance and reading age in Local weather.

## 1.5.0 — 2026-12-20

- Show nearby weather, date and time in Guide and Library when a Local channels region is saved.
- Choose Fahrenheit, Celsius, date and time only, or Off in Settings → Guide → Local weather.

## 1.4.0 — 2026-12-20

- Show Plex video recommendations, collections and Recently Added for each movie and TV section. Keep each row’s own order in See all.
- Return to the Servers list with the new connection selected. Add a visible way back from server details.
- Set up Jellyfin or AIOStreams by phone or remote and approve with Quick Connect.

## 1.3.0 — 2026-12-20

- Search linked Libraries together, group matching copies and choose a server without changing the primary.
- Keep the dropdown arrow visible on the Library switcher when a server has a long name.
- Keep search permissions, favorites and viewing progress separate for each viewer. Kids mode searches only the locked Library.

## 1.2.0 — 2026-12-20

- Add Plex, Emby and Silo alongside Jellyfin and AIOStreams, with QR setup and up to eight saved connections.
- Keep a primary Library, switch servers from Home and choose the order of backups in Settings.
- Recover automatic movie and episode playback on a verified matching copy while keeping progress with the original viewer.

## 1.1.0 — 2026-12-20

- Switch to seven holiday looks automatically by local date, preview them in Settings and restore the usual theme afterward.
- Browse full replays in a spoiler-free Replay Center in Sports.
- Check catch-up availability by playlist and see why a replay might be missing.
- Keep Library navigation responsive when new rows arrive or scrolling reverses.
- Recover from a stalled automatic server selection before the first picture while keeping the resume position.

## 1.0.0 — 2026-12-19

- Bring followed teams and saved games together in My games. Add early reminders, Calendar shortcuts, optional replay notices and alert settings.
- Browse provider recordings in Replay TV and set reminders for future Guide programmes. Add optional live channel recovery and color key shortcuts.
- Customize Library rows per viewer, page through Continue Watching and Next Up, manage server playlists and enable favorite episode alerts.
- Add Kids mode for a single server profile, random episode playback, optional recap and filler skipping, server intro and credit prompts, and Stop after this episode.
- Save Multiview groups on this TV and show tips during persistent stutter. Add a Quick check summary without account details.
- Fix a duration placeholder error that could break M3U catch-up links on Android.
- Clarify whether OK will open a show or movie in the Library calendar.
- Restore focus to the saved series when returning from Search while a profile’s Home rows are loading.

## 0.96.30 — 2026-12-19

- Return to Sports cards with Down from game options. After setting a reminder, Down selects the next scheduled game in the list.
- Keep Cancel focused while a reminder looks for a live channel, with one progress screen.
- Make Close reachable above the dates and to the right of a calendar game. The Sports bar can also close Calendar without losing the league or returning to stale game options.

## 0.96.29 — 2026-12-18

- Keep New episodes and See all in sync with progress and favorites. Preserve the nearest episode when a card leaves the list.
- Show episode numbers, dates and counts on posters. Add last successful reads and row counts to AIOStreams Profile data.
- Sort release dates off the UI thread and skip redundant artwork work during Home refreshes.

## 0.96.28 — 2026-12-18

- Open a dedicated list from See all on AIOStreams Upcoming and New episodes. Back restores the selected episode and its Home row.
- Show unstarted episodes from Favorite Series over the last 30 days. Keep one cover per series on Home and every qualifying release in See all.
- Refresh the visible Library once its window regains focus after resuming.

## 0.96.27 — 2026-12-18

- Move Upcoming above Favorites for AIOStreams profiles. Read every reported page and keep dated movies and episodes awaiting titles.
- Show the latest unstarted episode per show from the last seven days in New episodes. Keep Continue watching and Next up separate.
- Use the profile’s AIOStreams calendar for the selected month. Return to the selected movie or episode after viewing its details.

## 0.96.26 — 2026-12-17

- Coordinate loading cues across TV screens and prepare the next Library covers in the direction of travel.
- Separate video startup timings in the performance report and exclude Settings frames from the Library and Guide counts.
- Offer other versions during slow starts, show available subtitle and episode specs, and retry unresponsive saved destinations sooner.
- Show confirmed replay alternatives, reopen the source list from a failed replay, and resolve duplicate college team IDs against the scheduled matchup.

## 0.96.25 — 2026-12-17

- Show the selected stream’s available specs on Play and Resume. Keep playlist alternatives in Versions and clear Favorites messages when opening a different title.
- Return to All leagues from a filtered Sports view and follow live and replay lookups with the same loading design as Library.
- Make Guide sidebar visibility explicit in Settings and switch Christmas focus to cranberry red with white type.

## 0.96.24 — 2026-12-17

- Hold OK on AIOStreams Continue watching cards to resume, restart, manage favorites or clear one saved position across devices. Compatible servers also offer Drop show on episode cards in Continue watching and Next up.
- Library honors progress cleared on another TV and ignores stale replies after a history change.

## 0.96.23 — 2026-12-17

- Library uses the same Android navigation tone in all four directions and respects the TV and app sound settings.
- AIOStreams catalogs keep the server’s genre ID across pages. If the server rejects a full first page, Spare can request a smaller preview of the same catalog. Failed rows show a short reason beside the retry action.

## 0.96.22 — 2026-12-17

- AIOStreams playback checks the active profile for a newer position, including rewinds on another TV. Settings → Servers → Profile data shows sharing, activity totals, catalogs and preferences when available.
- Library prepares nearby artwork as the download queue clears. The performance report separates loaded and failed posters and explains the sources checked for a selected Sports replay.
- Retry can renew an expired server link for the same version at the saved position.

## 0.96.21 — 2026-12-17

- Added Start in Library under Settings → Library & Search. Each TV can open quietly and offer its profile picker before playback.
- Spare sends the final playback position when leaving for Home or standby. Older catalog replies no longer erase a Resume position, and missing AIOStreams episode positions get a brief check against the active profile.

## 0.96.20 — 2026-12-16

- Sports checks alternate event names, more versions and additional AIOStreams TV listings for the selected game. Replay details distinguish expired recordings, missing matches and unavailable versions.
- Updated college teams and retained unambiguous older abbreviations. The Guide uses named soccer competitions to distinguish clubs that share a city.

## 0.96.19 — 2026-12-16

- Sports finds more full replays, including delayed games and later UFC broadcasts. It uses the named competition to distinguish teams, prefers the original and starts repeats at their own airtime.
- Replay checks respect provider archive restrictions and explain timeouts, refusals, incomplete searches and expired recordings. About Spare includes the latest check counts.

## 0.96.18 — 2026-12-16

- Match AIOStreams Home when changing profiles. Catalogs that require a genre are available under Browse → Collection and stay out of automatic Home rows and rankings. Regular catalogs keep their server order.

## 0.96.17 — 2026-12-16

- Choose whether live TV plays while browsing Library on this TV. Turning it off stops the stream and reconnects to the same channel at the live point when you return. Existing playback and opacity preferences stay in place by default.

## 0.96.16 — 2026-12-16

- Match remote hints to the active Live TV, Sports and Search controls. Give Multiview a clear exit and make the remote Play key restart a finished replay like the on-screen button.
- Keep poster and episode focus visible on bright artwork. Explain delayed Search results, separate local IPTV favorites from Browse filters and return to the same collection and source.
- Keep episode airtimes together in Calendar. Show the inherited subtitle rule and explain when track choices apply to the series.
- Honor Instant navigation in the side menu, scale Guide times and categories, and bring the playlist editor in line with Settings.
- Retire unused catalog imports, navigation references and obsolete settings code. Keep existing saved preferences and playlist updates.

## 0.96.15 — 2026-12-16

- Keep the movie or episode title in place from version lookup through the first picture. Show cached Library artwork, a moving indicator and the selected source as it becomes available. The animation fades away as video starts.

## 0.96.14 — 2026-12-16

- Start loading saved posters before Library Home draws. Reuse the current viewer’s startup requests and show the first available personal row sooner.
- Prepare more posters when moving sideways. Keep the banner steady between taps and reuse the wide Continue watching and Next up rows on the way back.

## 0.96.13 — 2026-12-16

- Prepare upcoming Library posters between remote taps and display finished artwork on the selected row without waiting for scrolling to stop.
- Keep reading saved covers in Home, Browse and See all while downloads are busy. Home looks three rows ahead on regular TVs and two on low-memory TVs.

## 0.96.12 — 2026-12-15

- Reuse prepared Library cards across pauses and prepare the fourth row before scrolling on TVs with enough memory. Keep visible artwork ahead of idle work.

## 0.96.11 — 2026-12-15

- Prepare empty Library rows and poster cards between frames before the first scroll. Keep the smaller budget on low-memory TVs.
- Slide to the second shelf when it’s already on screen. Keep banner artwork steady while the remote moves past a title.

## 0.96.10 — 2026-12-15

- Keep recent searches and cached Library artwork separate for each server and viewer. Returning to the same profile restores its searches.
- Add an optional profile picker when opening Library from the side menu. Keep the current viewer on Back and skip the prompt when there is no one else to choose.
- Reduce work when loading and drawing posters. Skip the brief lookup message when a movie is ready to start.
- On startup, use newer server progress, skip finished titles and keep IPTV backups with the viewer who chose them.

## 0.96.9 — 2026-12-15

- Use the connected Jellyfin or AIOStreams profile for Home, Browse, search results, favorites and episode lists. Keep the server’s catalog order and respect empty results.
- Offer matching IPTV copies as playback backups. Find provider-only titles and saves through Browse. IPTV-only setups keep their full Library.

## 0.96.8 — 2026-12-15

- Keep the first arrow and OK in the profile picker while it opens, so a quick selection reaches the intended viewer.
- Refresh saved server grids in Browse and See all along with Library Home. Show the viewer and catalog count when the server responds.

## 0.96.7 — 2026-12-15

- Draw delayed poster titles inside the card so a row of slow covers no longer triggers extra Library layouts.

## 0.96.6 — 2026-12-15

- Prepare poster sizes while Library is idle and reuse them when covers change offscreen. Create fallback titles only for cards that need them.

## 0.96.5 — 2026-12-15

- Reuse the Library banner during rapid scrolling on supported TVs. Release the temporary layer before the next picture fades in, on a memory warning or after half a second at rest.
- Run weekly TV checks in a separate queue so they can finish without blocking a signed release.

## 0.96.4 — 2026-12-15

- Give added Multiview panes a matching lighter playlist feed when available. Show decoded resolution and return to the original on failure or full screen.
- Disable Remove view on empty Multiview slots and return focus to the same slot when moving up from the controls.
- Reuse recently visited Library rows and update favorite marks without rebinding every visible poster.
- Apply audio and captions together and defer episode list work during normal startup.
- Let profiles open before activity details arrive, show the new viewer's first usable rows sooner and discard late results from the previous viewer.

## 0.96.3 — 2026-12-15

- Hide the separate IPTV Continue watching row on server Home by default. Enable it in Library & Search without losing saved positions.
- Fit adaptive streams to their Multiview panes, preferring 720p or lower. Restore full-screen limits and keep track choices on exit.
- Prepare saved Library posters earlier and keep the banner steady while moving through rows. Skip extra poster fades during a slide.

## 0.96.2 — 2026-12-15

- Prepare nearby Library rows while idle, trim spare tiles under memory pressure and crossfade artwork without a new layout.
- Give Play a free lookup when an older request is still running. Reuse series matches and eligible server connections.
- Check alternative full replays and saved IPTV movies. Keep prelims, highlights and unrelated events out of full-game playback.
- Match live HLS speed across Multiview panes, preserve audio until a pane starts, and return the Guide to the playing channel.

## 0.96.1 — 2026-12-15

- Prepare cached Library artwork independently of network downloads and follow the direction of Browse navigation.
- Prefer compatible versions in the viewer’s audio languages, favor HD over comparable SD copies, and reuse fresh matches when reopening Versions.
- Identify Sports replay sources, keep results hidden in Versions and check for UFC main cards that begin after prelims.
- Keep full quality with empty Multiview slots and report each active pane’s playback and buffer readings in About Spare.
- Match sports and replay prompts to the player. Clear stale loading controls on failure and keep retry actions reachable with large text.
- Clear the rewind instructions when focus moves to Recent Channels.
- Size Catch-up programmes between the channel and day columns on first layout so labels and times fit.

## 0.96.0 — 2026-12-15

- Keep live TV steady during VOD checks. Up and Down tune channels from the recent-channel shortcut. Left from its first tile opens controls.
- Cover profile changes with the selected viewer’s avatar while the new Library loads. Open Home once and keep live playback running.
- Avoid loading extra pages in Browse when server and playlist results arrive at different times.
- Keep tournament dates visible alongside live standings on Sports cards.
- Follow AIOStreams audio and subtitle preferences unless the viewer overrides them. Retry missed playback stops for the same profile without overwriting newer progress.
- Confirm “Mark watched through” on supported episodes and show Recap and Filler labels. Sports can also find archived programmes in an AIOStreams TV guide.

## 0.95.6 — 2026-12-15

- Choose the viewer on Library Home to switch AIOStreams profiles. The full-screen picker shows the current viewer, watch history sharing and which profiles need a PIN or Quick Connect.
- Library shelves use the same smooth movement in both directions. Going up no longer jumps most of a row before easing into place.
- OK on live TV opens recent channels when available. Turn off **Recent channels on OK** in Playback for compact controls.

## 0.95.4 — 2026-12-14

- Library prioritizes the selected shelf and its saved poster after a quick scroll. Catalog rows are prepared off the main thread.
- Episode descriptions support remote Info and page scrolling. Episode stills, titles and previews stay readable as artwork arrives.
- Sports shows team initials for missing crests and names the source during replay checks.
- The Performance report keeps recent AIOStreams or Jellyfin start times separate from live channel changes.

## 0.95.3 — 2026-12-14

- Settings groups poster ratings, Library languages, voice search and recent searches in Library & Search. Languages also stay available in Playback.
- Sports gives the game clock more room and puts play and broadcast details in the selected game’s header. Upcoming start times and fight updates appear once.

## 0.95.2 — 2026-12-14

- Sports shows an animated progress ring while it searches for a replay, checks versions and opens a source. Back cancels the lookup. A manual retry keeps replay options on screen.
- Search, Versions, video startup and slow live channel changes share a smaller progress indicator. Instant navigation still shows loading activity.
- Repeated OK during replay lookup keeps the event selected. Sports shortens the header to fit, and Guide keeps Back on the channel when the clock catches up with a future slot.
- Movie details and Sports use title artwork when the source supplies no poster or team logos.

## 0.95.1 — 2026-12-14

- Sports checks visible final scores for full AIOStreams or Jellyfin replays alongside catch-up. Press OK once to play from the start or hold OK to see sources. Back cancels a pending request.

## 0.95.0 — 2026-12-14

- Movies and episodes can use external subtitles from AIOStreams and Jellyfin. Choose whether to remember language choices for a series or try another automatic version when the preferred audio is missing.
- Search puts recent numbered UFC main cards first. A slow server can correct the initial selection once, until you move the remote.
- Single-league Sports views include a week of results. Find a matching Library replay from a completed game, distinguish prelims from main cards and keep results hidden. RedZone can retry one eligible feed after a startup timeout.
- Library prioritizes the row where you stop scrolling. Multiview gives a newly tuned HLS channel up to three seconds to buffer before loading another pane.

## 0.94.28 — 2026-12-14

- Subtitles stay above the playback controls during movies, episodes and replays. They return to their original position when the controls close, including on a paused picture.

## 0.94.27 — 2026-12-14

- Library movies and episodes prefer English dialogue by default. Set audio and subtitle languages separately in Playback, and choose full, forced, conditional or no subtitles. The player shows the active tracks and lets you change them for one file.
- AIOStreams and Jellyfin versions show reported audio languages. Autoplay favors a confirmed language match over a known mismatch while keeping unlabelled results in place and IPTV as a backup.

## 0.94.26 — 2026-12-14

- Multiview uses the stream's own H.264 frame markers when present, reducing stutter on high-frame-rate channels. With three or four streams, it prefers 30 fps variants when available.
- Sports recognizes UFC cards by event number or headliners, checks other catch-up channels after failed requests and offers From start before tuning a confirmed live game. Incomplete archive searches can be retried.
- Compatible AIOStreams and Jellyfin results stay ahead of IPTV backups, even after a successful playlist play. In Versions, Right jumps to the backups and Left returns to the selected server result. A silent cached destination gets a fresh attempt through the original server link.
- Custom guide listings take priority over late provider responses while retaining past programmes for catch-up.

## 0.94.25 — 2026-12-14

- Multiview: removes the 0.94.24 TextureView change, which left an old frame showing around the first view and did not stop the first view's decoder errors on the onn 4K Pro, and the 0.94.23 layer-order change, which did not help either. Every Multiview view draws on its own SurfaceView again, and adding a view does not restart the others. The 720p cap and the dropped 60 fps request stay.

## 0.94.24 — 2026-12-14

- Multiview: every view, including the first, now draws through a TextureView instead of its own SurfaceView, so the views no longer each take one of the TV's few hardware video planes (OwnTV does the same). The first view's video moves to a texture only while Multiview is open and returns to its normal surface when it closes or while you pick another channel. The layer-order change of 0.94.23 is removed. On the onn 4K Pro one view always ran at about 11 frames a second with two views open; whether planes were the cause is not proven.

## 0.94.23 — 2026-12-14

- Multiview: the first view's video layer now sits above the others instead of below them, and adding a view no longer restarts the views already playing (the restarts of 0.94.21 and 0.94.22 are gone; the 720p cap and the dropped 60 fps request stay). On the onn 4K Pro the first view was always the one that starved, about 10 frames a second with two views, so this tests whether the bottom video layer is the cause. Measured on one TV; the cause is not proven.

## 0.94.22 — 2026-12-13

- Multiview: adding a view now restarts the views already playing so every view's decoder starts at the same moment, and the second view no longer waits behind the first. On the onn 4K Pro the TV's video chip starved whichever views were already running when another started: the first view fell to about 10 frames a second with two views, and the second to about 20 with three, whichever channels were shown. Measured on one TV; the cause inside the chip's driver is not proven.

## 0.94.21 — 2026-12-13

- Multiview: while Multiview is open the first view no longer asks the TV's video chip for 60 frames a second, every view plays at 720p when its channel offers it, and the second view starts a moment after the first. On the onn 4K Pro a 1080p/60 channel such as RedZone as the first view fell to about 11 frames a second and reset its decoder every two seconds as soon as a second stream played. The first view restarts briefly when Multiview opens and closes. (Measured on one TV; the cause was not proven.)

## 0.94.20 — 2026-12-13

- Multiview: OK on a live game card now adds that game straight away while you are adding a view, instead of opening the card's options and searching for a stream by hand. Hold OK on a card still opens its options and "Choose stream".
- Multiview: Add game now opens the games, not the stream list of the game already playing.

## 0.94.19 — 2026-12-13

- Multiview: choosing a game after Add game now adds it as another view and the channel already playing stays put. In 0.94.18 (and before) OK on a live game card, "Find streams", a guide event card or the RedZone card played the game full screen and closed Multiview. Only the longer "Choose stream" route added a view.

## 0.94.18 — 2026-12-13

- Multiview: the empty pane now says "＋ Add game" and opens Sports, so a second live game is one OK away. It had read "Add channel" since 0.10.1 and opened the channel guide, which is not where a game is. The "Add channel" button in the bottom row still opens the guide.
- The panel that opens when you press OK on a live channel shows every action on one row: Guide, Start over, Other streams, Previous channel, Catch-up, Multiview, Sports overlay, Favorite and Subtitles (each only when it applies). The "More" button is gone, so Multiview, Catch-up and Previous channel are no longer a second step away.

## 0.94.17 — 2026-12-13

- When a Library copy fails because its server answered with a web page, a data file or an archive instead of video, the on-screen message now says so in plain words, with the page's title for a web page (a login or access page names itself), instead of only "That version would not play". The same sentence leads the message when the last copy cannot start. It needs no new network request: it reuses what 0.94.14 and 0.94.16 already read from the reply.

## 0.94.16 — 2026-12-13

- The performance report now names the add-on, service and indexer of every Library version that fails to start, including one picked from the player's version list (it used to show it only for a version started from the Library). When a server answers with something that is not video, the report also gives its status, content type, length and the file's first eight bytes as hex (a file's own signature, nothing from its content). Nothing about which version plays changes.

## 0.94.15 — 2026-12-13

- A Library version now shows the add-on's own name for it (as other AIOStreams apps do) under the server's name in the version list, and the performance report says which add-on, service and indexer a version that fails to start came from. Plain words only (no emoji, links or symbols), shortened. Nothing about which version plays changes.

## 0.94.14 — 2026-12-13

- When a Library version answers with a web page instead of video, the performance report now also names the page's own title (for example "Just a moment..."), read for at most a fraction of a second so the next version still starts at once. Only the title's plain words are kept, shortened, never a link, a long token or the rest of the page. Nothing about which version plays changes.

## 0.94.13 — 2026-12-13

- A Library version whose link answers with a web page instead of video (or with not found) now stays at the back of the list for six hours, not thirty minutes, so a title with several dead versions starts on a working one the next time. A version that plays still goes first, and a failed one is only moved last, never hidden.
- The performance report now says more about such a reply: the HTTP status, content type, announced length, redirects and the server's software name. It never records an address, a token or any of the page.

## 0.94.12 — 2026-12-12

- A Library title whose first versions are dead now reaches a working one sooner. The first version still gets one retry; a later version with more copies behind it moves on at once instead of spending another retry and wait on each. The last copy still gets its retry.

## 0.94.11 — 2026-12-12

- A channel that fails to play now stays in your guide and Favorites. Before, a missing stream hid the channel for 15 minutes, so a provider outage could make a favorite vanish and keep vanishing. Sports still skips a channel that just failed. The Settings page is now Playback › Recently failed channels.

## 0.94.10 — 2026-12-12

- When Retry fails again, the cursor stays on the button you've moved to, such as Start over or Versions, instead of jumping back to Retry as you press OK.

## 0.94.6 — 2026-12-10

- Back from Search restores the previous Guide channel, category and time. Choose Filter Guide to apply a channel-name search explicitly.
- Label same-name movie results with their release years and identify 24/7 feeds on their posters. Look up missing listings for the first few matching channels while Search is open.
- Show the Library header and shelf placeholders while a cold Home loads. Darken Guide rows so programme names remain readable over live footage.

## 0.94.5 — 2026-12-10

- Open a Library movie or episode in the player as soon as Play is pressed. The title stays in place through version lookup and file loading. Back cancels a lookup and restores the selected card.
- Show Continue Watching as soon as the server returns it and prepare the first four covers from the TV’s artwork cache.
- Prepare reusable Library poster views during idle frames to reduce the work when a new shelf scrolls into view.

## 0.94.4 — 2026-12-10

- Load the focused Library poster while neighboring covers wait for a rapid D-pad scroll to finish. Start fetching a missing catalog as soon as focus rests on its row.
- Recognize HTML pages, JSON documents and common archives returned for server movies and episodes from their opening bytes. Continue to the next available version in the existing order.
- Include the recognized reply type, when available, and the bytes received for unsupported server results in the playback report.

## 0.94.3 — 2026-12-10

- Favorite series open at their latest aired episode. Its card and episode details identify a new, unwatched or in-progress release.
- Continue watching reflects the position where this TV stopped, including backward seeks and finished titles, while the viewer’s server catches up.
- Group fast remote taps into one scrolling gesture and reuse measured shelf heights while navigating Library.
- Compare playback attempts in About Spare using per-play result, link, filename/size and release numbers. Filenames and addresses stay out of the report.

## 0.94.2 — 2026-12-09

- When the player cannot recognize a Jellyfin or AIOStreams file, try the next available copy at the same position. If only one copy remains, give its source a second chance to return video.
- Identify unrecognized video formats in the playback report and keep the network snapshot when a stall coincides with dropped frames.
- Keep late reads from a previous live channel out of the new movie’s startup timer so a silent source can recover on schedule.
- Keep focus on the remembered movie when a refreshed Library row briefly selects its first visible poster.

## 0.94.1 — 2026-12-09

- Give the highlighted Library poster first priority when artwork is queued. Returning to a catalog preloads the movie you left selected, even if the server moved it.
- Restore remote focus to that movie when a catalog refresh moves it beyond the visible posters.
- Start a ready Jellyfin or AIOStreams movie or episode while unrelated catalog reads are still running.

## 0.94.0 — 2026-12-09

- Recently watched keeps one poster per series. Choose See all for the profile’s movies and individual episodes in viewing order.
- Place favorite stars at the bottom right across Home, Browse and Search, clear of episode labels, ratings and playback progress.
- Use the TV’s Up navigation sound in both directions through Library and when moving in Settings. The app and TV mute preferences still apply.
- Prioritize the selected row’s artwork and read ahead in either direction on Home. Let Play skip queued detail lookups and use matching IPTV backups after server timeouts.
- Keep existing TV update links and the Android signing identity while separating signed downloads from development.
- Size the isolated TV test image to fit GitHub’s private runners and preserve emulator launch errors in job logs.

## 0.93.1 — 2026-12-08

- Keep the same signed APK, update manifest and checksums for existing installations.
- Include the matching FFmpeg source, decoder build instructions and license notices.

See [Releases](https://github.com/mot1us/spare/releases) for version-specific changes.
