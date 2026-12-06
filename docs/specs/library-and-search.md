# Android Library, Search, and provider catch-up

## Scope and owned data

Library provides provider movies, series, episodes, Watchlist, and Continue
watching. Search combines these titles with live channels and current/upcoming
programme matches across enabled playlists. Provider catch-up is entered from the
Guide and remains separate from movie/series catalogs. These features do not
record streams, maintain a timeshift buffer, or supply content.

`OnDemand` describes a movie, series, episode, or catch-up item, including its
provider ID, playlist owner, display metadata, and playback URL where applicable.
Xtream IDs use distinct `movie:`, `series:`, and `episode:` prefixes. Episodes keep
their parent series, season, and episode numbers. A series is a browsable parent,
not a playable stream. `WatchProgress` records an item, position, duration, and
last-updated time. `LibraryFavorites` owns saved movies/series and watched episode
IDs. Sensitive persistence follows [Android provider storage](android-provider-storage.md).

`VodCatalog` reads provider metadata; `LibraryCatalog` shares encrypted catalog
indexes/imports; `LibraryController` owns browsing, detail/episode requests, and
progress selection. `PlaylistSearch` searches provider catalogs, while
`PlaylistLiveSearch` searches the current merged guide. `MainActivity` hands a
selected item to the existing primary player under the [playback contract](playback.md).

## Layout and remote

- A tab line across the top holds Movies, Series, Up next, Watchlist and Continue
  watching, then the page's actions (sort, Watchlist, Search, Refresh). Left/Right
  walk the line, Left from its first entry opens the main dock, Down enters the titles.
- Under it, a banner shows the focused title's artwork, name, facts and plot; its
  text fades in as the cursor moves and waits while a key is held.
- Movies and Series open on full-width rows. A category grid keeps the category list
  on its left. Up from the first row or grid line returns to the tab line; Left from
  a row's first tile opens the main dock. Back from the titles goes to the tab line,
  and Back again leaves Library.
- Poster artwork that arrives after its tile is drawn fades in. Posters already saved
  on the TV are read and decoded on a thread of their own, never queued behind downloads.

## Catalog loading and bounds

- Xtream movies and series use separate endpoints. Movie playback uses the
  validated provider direct URL or a standard encoded route; selecting a title
  resolves one file and does not probe alternate formats. Episode lookup is
  explicit for a selected series and sorts results by season/episode.
- M3U movie browsing uses entries marked as media. M3U does not provide Xtream
  series enumeration. Its imported media entries can also appear in Search's live
  result section; they have no live programme match.
- Library/Search load catalogs on demand. Startup and a missing live-programme VOD
  hint must not automatically download the full VOD catalog. Already restored
  catalog indexes can answer those hints without a network request.
- Category browsing can load a single provider category. Explicit playlist-wide
  search uses full movie/series indexes and reuses shared imports. Missing category
  metadata falls back to bulk catalog browsing. A complete, usable catalog younger
  than six hours can be reused unless refresh is explicitly requested.
- Streaming imports accept at most 100,000 records, publish a small initial batch
  followed by batches of at most 64, and retain compact searchable/display fields.
  Lean full-catalog responses are capped at 64 MiB; non-lean responses at 24 MiB.
  Unknown JSON fields are skipped. Partial results are useful but are never marked
  as a complete provider inventory.
- The encrypted index owns chunks of at most 512 entries. Current compact indexes
  can reconstruct standard movie URLs from the source instead of repeating
  credentials in every title. Legacy encrypted pages remain readable; disk restore
  bounds the index to 2,000 chunks and page reads to 512 records.
- Two shared import workers serve catalog consumers. Identical work coalesces;
  leaving a Search surface may let useful metadata work finish, while source
  invalidation cancels producers and rejects obsolete partial/final publication.
  UI query changes cancel obsolete reads without restarting a shared download.
- A failed refresh keeps useful saved data and displays a retry state. A partial,
  absent, or failed index does not prove a title is absent from the provider.

Series info is capped at an 8 MiB response, 1,000 season groups, and 20,000 parsed
episodes. The browsing memory cache retains at most five series, each with at most
2,000 episodes. These bounds do not imply that every episode is globally searchable.

## Search and live-programme VOD matching

Search supports All, Live TV, Movies, Series, and Episodes filters. Blank text does
not publish title results. Text normalization is shared with channel matching;
voice input supplies editable text to the same flow. Episode results come from
episodes already opened or retained in viewing history, not a provider-wide crawl
of every series.

Text matches when the whole normalized text is found, or when every word of it is
found in any order (`ChannelSearch.Query`): "nba raptors" finds "NBA 05: Raptors vs.
Rockets". The guide filter, live search, programme titles and Library titles share it.

Catalog search returns at most 40 matches per kind per provider, then deduplicates
by playlist and item ID with an overall 120-title cap. Live search has its own
200-results-per-provider and 400-result total caps (40 and 120 until 0.65.5, which hid
a third of a playlist's "BBC One" channels). It ranks exact current programme titles,
exact upcoming titles, channel names, partial programme matches, then channels found
only by their category (words may fall between name and category) in that order.
Upcoming programme matching is limited to three hours.
Identical provider-local IDs from different playlists remain distinct selections.

Search shows one card per series (`SeriesCopies`): copies in several playlists, or
listed several times in one, whose names match without version, language and year
tags. Remakes (release years more than one apart) and versions tagged for different
countries stay apart; a copy without a year or country goes with the others only when
they agree. The active playlist's copy opens. Its page, opened from Search, has a Source
row between its name and its episodes naming up to six copies by playlist (plus quality
or category for two from one playlist), with the shown one marked. Choosing another
opens that copy's own episodes, progress and Watchlist state; Back still returns to the
same result. Up from the episodes reaches the row. A series opened in Library has none.
Episodes of a series that was found are listed only under the Episodes filter: opened or
watched episodes match whenever the provider puts the show's name in their titles.

The live programme's “Watch from beginning” action uses `VodStart` to match an
exact normalized movie/series title and compatible release year in saved indexes.
Quality variants of one title may select a preferred variant; remakes or
movie/series ambiguity require a choice. An identified episode requires one exact
season/episode match from its series. Movies and resolved episodes start at zero.
This action must never substitute a catch-up or guessed timeshift URL.

`VodAvailability` bounds the “Checking for VOD” state to eight seconds for a pending
incomplete catalog. A complete index can report no match immediately. An unfinished
or failed import reports that limitation rather than claiming the provider lacks
the title. Missing child media resources do not suppress a catalog title; endpoint
suppression follows the shared [missing-media rule](playback.md).

## Viewing progress and Watchlist

Movie/episode progress is local, encrypted, and scoped to provider account identity.
The player periodically saves progress during playback and saves on relevant
navigation/lifecycle transitions. Continue watching retains at most 100 items,
requires at least ten seconds of progress, and removes ended titles or titles
within the final 30 seconds of a known duration. Catch-up does not become a movie
or episode resume record. Seeking is available only when the media is seekable.

Watchlist accepts at most 200 movies/series. An initial episode check establishes a
baseline; later additions count as new until watched. Removing a saved series does
not erase completed episode IDs. Per-series episode/new sets retain at most 5,000
IDs; the watched set retains at most 10,000. A refresh checks up to 24 due series,
normally no more often than every 15 minutes, using a 20-second scheduling window
and bounded individual provider calls. Provider failures leave prior state intact.

Back/Stop from a movie or episode stops playback and returns to Library. The
Library action during playback pauses the same player for browsing. Back from
catch-up returns to the live channel. Browsing and search must not create a second
video player or steal source ownership from the selected item.

## Advertised provider archives

`Catchup` requires known archive metadata, a positive advertised duration, and a
supported mode (`xc`, `default`, `append`, or `shift`). Template modes also require
an explicit template. Capability inventory includes all advertised channels,
independent of category/guide filters. Old cached duration fields alone do not
establish archive support.

A replay must have ended, fall inside the advertised window, and last no more than
24 hours. Xtream archive URLs use encoded provider credentials, UTC start time,
and rounded-up minute duration. M3U templates substitute only supported placeholders;
unresolved braces or disallowed URLs reject the replay. Live URLs are not guessed
into archives for unadvertised channels.

Watch from start (`StartOver`, the player menu's From start) requests the same archive
for something still on air: from a live game's start, or the programme's, up to 30
seconds before now. It is offered two minutes in and up to a day back. The playing
channel's archive is used when it has one; otherwise, for a game, the best-quality
stream of that game that advertises an archive among those Other streams offers with a
listing or channel-name match (never unconfirmed coverage), then any archived channel
whose guide lists the game now. Other quality versions of the playing channel (same name
without country, quality or latency words) are candidates for any programme; one is used
only when its guide listing, or the provider's archive listing, shows the same programme
(the game's teams or the title) at the start, or when neither listing exists. Only channels
that keep catch-up are compared, in the background and once per lineup: opening the details
never waits for it. From start appears only once an archive is found, for a game as for
any programme; a search that found none is repeated after five minutes. It plays with the Library controls (Start over, seeking where
the media allows, 30-second skips) and shows how far behind live it is. Spare never seeks
inside a provider's archive: some report a length of many hours and never answer a seek. Every
move asks for a new archive up to the new live edge instead: reaching the end of a request and a
reconnect after a stall ask from where playback reached; skips, the timeline and Start over ask
from the chosen time (presses within 0.7 seconds make one request), never before the programme's
start. An Xtream archive is asked for by the minute, so a move forward asks from the next whole
minute and others from the minute before. The controls count from the programme's start to the
live edge, whatever length the archive reports. Within 90 seconds of live it returns to the live
stream. Go live, Back and Stop return to the
stream that was playing, with the game's other streams kept. Progress is not saved.

Hold Left while watching (`LibraryController.openHistory`) lists the channel's programmes. Beside
them stand the channels of the section last browsed (category, Favorites, Local or All channels;
the channel's own category when it is not in that section, as after Sports). Left from the
programmes enters that column; the channel the cursor rests on (0.12 s) shows its saved guide, and
0.15 s later its provider is asked once for the archive; the list stays on the programme on now as
older ones arrive. The guide's short per-channel reading (`get_short_epg`, at most three at once, with
its pauses for a busy provider) covers the channels on screen, 24 below and 12 above, so a channel
without a saved guide has what is on now before its archive answers. Once the shown channel's archive
is in, the next channel, the one behind and the second next are read, one at a time; a refusal (401, 403,
429, 503) stops that until the list reopens. Reads of channels more than two from the cursor are cancelled. Listings are kept for ten minutes (48 channels). A list
still being read shows no empty message ("Loading…" after 0.7 s). OK on a channel, or on its programme on now, watches it; Right enters its programmes and
Right again the days. A channel name too long for one line is cut in the middle when there is something on now
to show under it. Browsing keeps the picture playing; Back closes to it.

Xtream archive listing tries `get_simple_data_table`, then the legacy spelling
`get_simple_date_table` when the first fails or is empty. Both share one deadline;
a working first response avoids a second request. Each response is bounded to
4 MiB and parsed by `XtreamEpg`. Saved guide history remains usable on failure.

## Optional descriptive metadata

An explicitly configured HTTPS Stremio-compatible manifest may enrich titles and
programme artwork. It receives a normalized title or external metadata ID, never
provider credentials or playback URLs, and cannot replace the selected provider
stream. Release year constrains local matching. Each metadata search consults at
most two compatible catalogs per media type; live-programme enrichment checks
both movie and series. Responses and results remain bounded; ambiguous matches
leave provider metadata intact. Configuration, cached metadata,
and provider ownership remain separate from playback authority.

## Browsing across sources (0.74.0)

Movies and Series open on All sources when more than one source offers that type. Each source can be selected using the remote. A playlist keeps its category shelves. Server libraries and the combined grid fetch additional pages on demand. The combined grid prefers the server’s entry for a confirmed match and keeps ambiguous remakes accessible. A copy grouped under a Search result travels to that title’s Versions page. Versions groups choices by source and gives otherwise identical labels a copy number. Server episodes keep their progress, while episodes exclusive to a matching playlist use that playlist’s progress on the TV.

## Jellyfin servers

A Jellyfin server, or a service that answers as one (such as a self-hosted AIOStreams
with its Jellyfin endpoint), is a Library source of its own. It never joins the live
lineup or the playlist list's channels.

- Settings › Servers › Add Jellyfin server (its own page since 0.70.0) takes the address and signs in with Quick
  Connect: Spare shows the server's code (and a QR code of the address), checks every
  3 seconds for up to 5 minutes, then keeps only the user ID and access token, encrypted
  (`jellyfin-servers.enc`). No password is entered on the TV. One server for now; its
  page can allow or refuse plain-HTTP links and remove it. The address field has no
  autocorrect, Go asks for the code, and the keyboard closes on every page change.
- A server is Library's main source (0.70.0). Since 0.71.0 the tab line is Home, Movies
  and Series for everyone, and Library opens on Home the first time after Spare starts or a
  server is added.
- Home with a server (0.71.0) shows the server's lists: Continue watching, Next up, Coming
  up (`/Shows/Upcoming`: episodes of the user's shows that have not aired, with the day;
  OK opens the series), Favorites and Recently watched (played titles, newest first). Then,
  only when there are some, "Continue watching · <playlist>" and "Watchlist · <playlist>"
  for titles played or saved from the playlist itself, then one row per movie or show
  library (music, photos, books and Live TV are left out). A row's See all opens the
  library as a paged grid. It requests more titles as the viewer scrolls.
- Home without a server shows the TV's own lists for the playlist: Continue watching (movies
  and episodes, one tile per series), Up next (read on its own thread and filled in when the
  series' episodes have been checked), Watchlist, then Recently added movies and series when
  those catalogs are already in memory. Every list row has See all, which opens the list's
  page; Back returns to Home. When Library reopens and Home would be empty, it shows Movies
  instead (and tries Home again next time); choosing Home explains what will fill it.
- Calendar (0.72.0): with a server, Home's Calendar button (and Coming up's See all) opens a
  month grid like the Sports calendar. It lists every episode with a premiere date of the
  server Favorites plus the shows in Next up and Continue watching (up to 40 shows, read three
  at a time and shown as they arrive, kept 30 minutes or until the server changes). A premiere
  at exactly midnight UTC is a date without a time and stays on that day; any other time is
  shown in the TV's time zone. OK on an episode opens its show; Back returns to the calendar,
  then Home. Without a server there is no calendar (the playlist gives no air dates, and show
  names are not sent to any schedule service); Up next keeps marking new episodes.
- A server's movie or series can be added to or removed from the server's Favorites
  (`POST`/`DELETE /Users/{user}/FavoriteItems/{id}`); the button says Favorites.
- A series opens on the season of its first unwatched episode, with the server's resume
  points and watched marks. A movie's page lists the versions this TV can decode in the
  server's own order (so the service's sorting and filters stand); Dolby Vision without
  a fallback layer needs a Dolby Vision display and decoder. Play starts the first one
  at the server's resume point. Versions are labelled from their streams (resolution,
  range, codec, sound, size), never from decorated names. Versions (0.70.0) opens every
  version as a full-width list; Back returns to the page with the cursor on Versions.
- Playlists are a backup (0.70.0): a server movie's versions are followed by the same
  movie from the enabled Xtream playlists' saved catalogs, matched by cleaned-up name and
  year, labelled with the playlist. Play falls back to the best of them when no server
  version can play here; a backup starts at the server's resume point and, since 0.71.0,
  is reported to the server as that title (and not saved to the TV's own history).
- A server version that fails is asked for once more (a debrid resolver answered 404 and
  then redirected a moment later), then the next version plays from the same point, then
  the playlists' copies; an established stream that drops without an HTTP error reconnects
  as usual. Only a version whose picture started is reported. The player's controls name
  the source: "From <server> · <version>" or "From <playlist>".
- Search (0.70.0) asks the server too. Its movies and shows lead the results; a playlist
  movie with the same name and year, or a series with the same name, is folded into the
  server's card rather than shown again. Since 0.72.1 (`SearchTitles`) the series match
  ignores language and country tags ("EN - Show") and years one apart, a playlist movie
  without a year folds in when the server lists only one movie of that name, a folded
  series' episodes are left out with it, and the server's round-the-clock channel named
  after a show it lists ("Show", genre "24/7 …") is not a second card. Other copies stay
  on the title's page as versions. Results are ordered by how well the title's name
  answers the search (`SearchTitles.match`): the name itself, a name starting with it
  (spin-offs), a name holding every word, then the server's other matches; each source's
  own order stands within a rank. Cards name their server or playlist only when results
  mix sources (or several playlists are enabled).
- Search opened from Library (its search button, or the menu while Library is open)
  returns to Library on Back, without leaving its words as a guide filter (0.72.1).
- A movie's page (0.72.1) labels Play with the resume point ("Resume 3:12 · <version>")
  and adds Start over (`library-start-over`) when the title was left part-way; for a
  playlist movie the point is this TV's for the version Play starts. Calendar shows on
  Home only.
- Starting a server title (0.72.1): Play reuses the versions its page asked for within
  the last three minutes instead of asking again. Where the server's link redirected is
  remembered for half an hour (`Destinations`, at most eight titles), so the title's later
  requests (its index, each seek) go straight to the file; if that address fails, the
  server's link is asked again.
- Playback is reported to the server (`/Sessions/Playing`, `Progress` with the 10-second
  save, `Stopped`), so its Continue watching and Next up follow. Server titles are not
  written to the TV's own viewing history or Watchlist; their links can carry the sign-in.
- The token goes only in the `X-Emby-Authorization` header, or in a stream link the
  server itself builds for a file it streams; it is never logged.

- Episodes have playlist backups too (0.73.0): when a server episode starts, the enabled
  Xtream playlists' saved Series catalogs are searched for its show by the name the server
  gave (`LibraryCatalog.sameSeries`: language and country tags ignored, years within one,
  or the same IMDb/TMDB id), up to three shows a playlist; each one's episodes are read and
  the one with the same season and episode number kept (`SeriesCopies.episodeAt`). Up to
  six copies join the fallback chain after the server's versions. The search runs beside
  the start and never delays it; an episode without numbers, or whose series name the
  server did not give, has none. A playlist that did not answer is asked again next time.
- Copies match by IMDb or TMDB id (0.73.0) where the provider gives one: the catalog index
  keeps a sorted table of id hashes (index file version 4; an older file finds nothing by
  id until the catalog is saved again), so a movie named differently is still found with
  every version grouped with it. Search folds a playlist title with the server title's id
  into its card (`SearchTitles.sameId`); `tmdb:0` is no id.
- When the server cannot be asked for versions, or none plays here, Play (with no version
  chosen) starts the first playlist copy instead, with a toast naming the playlist, at the
  server's resume point (0.73.0); an episode's copies are read then if not known yet.
- Hold OK (0.73.0): on a server episode it opens the episode's page (Resume/Play, Start
  over, Versions with the server's versions, then playlist copies once read; no Favorites
  button); OK still plays at once. On a server movie or series it toggles Favorites on
  the server. Back from a page returns to where it was opened (its library, the series'
  episodes or Home).
- Next after a playlist copy of a server episode finds the copy's place in the server's
  episode list by season and episode number (`SeriesCopies.placeOf`).
- Server Home (0.73.1) reads its six lists side by side (`readServerHome`, five reader
  threads) and is read ahead eight seconds after start and when a server is added
  (`prefetchServerHome`), so Library opens on it and refreshes behind. An empty page
  shows the loading bar while busy, with or without the Nostalgia animation.
- Copy TV Watchlist (0.73.0): a server's Settings page, when the TV has Watchlist titles on
  its enabled playlists, offers to add them to the server's Favorites; the sign-in note
  mentions it. Each title (each once across playlists and versions, at most 200) is
  searched on the server by its plain name and matched by id, or by kind, name and year
  when exactly one server title fits (`WatchlistCopy`). The TV's Watchlist is unchanged;
  a toast says how many were added and how many were not found.

## Verification and limits

`OnDemandTest`, `CatchupTest`, `LibraryFavoritesTest`, `VodStartTest`,
`VodAvailabilityTest`, `PlaylistLiveSearchTest`, and `RefinementTest` cover pure
contracts under [`app/src/test`](../../app/src/test/java/io/github/mot1us/spare/).
The isolated device suite exercises catalog reuse, combined search, exact episode
start, encrypted/account-scoped viewing history, missing media resources, and the
shared player through `guideAndLibraryShareSearchAcrossChannelsMoviesSeriesAndKnownEpisodes`,
`liveProgrammeCanStartItsVodMovieOrIdentifiedEpisodeWithoutUsingCatchup`,
`continueWatchingPositionsAreEncryptedScopedAndClearedWhenFinished`,
`missingVodSegmentsKeepTheTitleWhileMissingEndpointsHideIt`, and
`libraryMoviesSeriesArchiveAndFontUseSamePlayerAndReturnToLive`.
Use the [testing workflow](../TESTING.md) for changes to these behaviors.

Provider catalog completeness, archive availability, seek support, and metadata
accuracy remain external limitations. No finite Search result cap or saved index
establishes an exhaustive current provider inventory.

## Change notes

- 2026-11-10: Established the existing Library, Search, history, and provider
  catch-up contracts from implementation and regression coverage.
- 2026-12-02 (0.67.0): Search groups the copies of a series and its page offers each as a
  source (`SeriesCopiesTest`, `searchShowsASeriesOnceAndItsPageOffersEachPlaylistAsASource`).
- 2026-12-02 (0.67.1): Episodes of a found series stay under Episodes; From start needs a found
  archive (`SeriesCopiesTest`, `fromStartIsNotOfferedForAGameWithoutCatchup`).
- 2026-12-02 (0.68.0): Hold Left browses the section's channels
  (`holdingLeftAlsoBrowsesTheOtherChannelsOfTheCategory`).
- 2026-12-02 (0.68.3): Hold Left reads the channels around the cursor ahead
  (`holdingLeftShowsChannelsWithoutASavedGuideAtOnce`).
- 2026-12-03 (0.68.4): A slow provider answers the channel under the cursor first
  (`holdingLeftOnASlowProviderAsksForTheChannelUnderTheCursor`).
- 2026-12-03 (0.68.5): Long channel names leave room for what is on now
  (`holdingLeftShortensALongChannelNameSoWhatIsOnNowFits`).
- 2026-12-03 (0.68.6): A stall in From start resumes where playback reached
  (`StartOverTest`, `aStallInFromStartResumesWherePlaybackReachedNotAtTheBeginning`).
- 2026-12-03 (0.68.7): From start never seeks inside the provider's archive; skips ask for a new one
  (`StartOverTest`, `aStallInFromStartResumesWherePlaybackReachedNotAtTheBeginning`).
- 2026-12-04 (0.69.0): A Jellyfin server added with Quick Connect gets its own Library tab, and
  playback is reported to it (`JellyfinTest`, `aJellyfinServerIsAddedWithAQuickConnectCode`,
  `aJellyfinServerHasItsOwnLibraryTabAndPlaybackIsReportedToIt`).
- 2026-12-04 (0.70.0): The server leads Library and Search, playlist copies are backup versions, and
  versions open in a list (`aJellyfinServerHasItsOwnLibraryTabAndPlaybackIsReportedToIt`,
  `aMovieListedInSeveralVersionsShowsOnceAndItsDetailsOfferEachVersion`).
- 2026-12-04 (0.71.0): One Library home with the lists; a server fills it and keeps Favorites
  (`JellyfinTest`, `aJellyfinServerHasItsOwnLibraryTabAndPlaybackIsReportedToIt`,
  `libraryHomeLeadsWithContinueWatchingAndWatchlistAndCountsFrames`, `upNextOffersTheNextEpisodeOfAStartedSeries`).
- 2026-12-05 (0.72.0): The episodes calendar for a server's shows (`EpisodeAirsTest`,
  `aJellyfinServerHasItsOwnLibraryTabAndPlaybackIsReportedToIt`).
- 2026-12-05 (0.72.1): Search shows a title once; server titles start sooner (`SearchTitlesTest`,
  `DestinationsTest`, `providerRedirectChainPreservesByteRangeAndEncryptedAddonSettings`,
  `aJellyfinServerHasItsOwnLibraryTabAndPlaybackIsReportedToIt`).
- 2026-12-05 (0.73.0): Episode backups, id matching, Copy TV Watchlist, copies when the server fails, episode pages (`SeriesCopiesTest`,
  `LibraryVersionsTest`, `SearchTitlesTest`, `WatchlistCopyTest`); device tests not run (owner: no more testing).
