# Android Sports

## Purpose and scope

Sports combines public schedules and scores with coverage found in the user's
enabled playlists. A scheduled event is independent of whether a playable stream
exists. Sports never supplies subscriptions or stream URLs from a scoreboard,
and it does not open video connections to discover coverage or measure quality.
Playback and multiview remain subject to the [playback contract](playback.md);
provider ownership and encrypted files follow
[Android provider storage](android-provider-storage.md). The


The Android league registry covers NFL, MLB, NBA, NHL, Premier League, MLS,
Champions League, NCAA football (FBS/FCS), men's and women's basketball, and
college baseball. The first Sports visit requires league selection before
scoreboard loading. The league rail, Today/Live/date picker, followed teams,
reminders, stream choices, and completed-game replays are separate views of the
same event identities. Each league retains its browsing position. RedZone is a
playlist destination, not a fabricated scoreboard event.

Sports opens on Top games (`SportsHome`), its home page: live games from every
chosen league (followed teams, then professional before college), then up to 12 of today's next games and 8 of today's results,
followed teams first and professional leagues before college; a game that ends
moves to the results. No league is selected there. Choosing a league shows that
league's day (live, upcoming and results). Today keeps the league on screen, or
lists every chosen league when none is picked; OK on the picked league again
takes it off. A date and the calendar list one league (the last chosen) or a
mix. The calendar's month fill counts each day on its loading thread and hands
the counts over in batches about once a second; day tiles always have their
second line, so a count redraws a tile without laying out the screen. A broadcaster's channel
offered as a possible stream is dropped when its own guide names a different
matchup at that time. OK on the RedZone card plays the best feed already known
rather than first asking provider guides for a sharper one.

Live now also lists guide coverage (`SportsGuideCoverage`): golf, tennis, motor
racing and fights airing now whose listing says "live" and names the sport
(title or description, or the channel name when the title names no other
sport). Studio shows, replays, previews and highlights are excluded; listings of
the same event are grouped into one card of channels, at most 24 cards. These
are guide evidence, not scoreboard events, and appear only on Live now.

Provider event slots (`EventChannelNames`): categories with three or more
numbered or "no event" channels are re-read from Xtream providers (categories
list plus `get_live_streams&category_id`, at most eight categories) every 10
minutes while Sports is open. Fresh names are used only for matching and stream
labels; the saved lineup and guide are unchanged until the next full refresh.

`scripts/sports_team_directory.py` captures ESPN's full team lists for the
`SportsTeamDirectoryAuditTest` report (developer use only; the app makes no such
requests). The test is skipped unless `SPARE_TEAM_DIRECTORY` names a capture.

## Owners and data contracts

| Owner | Responsibility |
| --- | --- |
| `SportsLeagues`, `SportsCatalog` | Supported competitions, stable team IDs, provider aliases, and public scoreboard paths. |
| `SportsSchedule`, `LiveSports` | Bounded schedule requests, parsing, saved snapshots, date selection, and game-to-guide matching. |
| `SportsGuide`, `SportsStreams` | Team recognition, coverage evidence, stream ranking, and automatic-choice eligibility. |
| `SportsStreamCache`, `SportsBrowseWork` | Session coverage reuse and bounded work for the focused/visible games. |
| `SportsReplays`, `SportsReplayDiscovery` | Historical guide matching and metadata-only provider archive discovery. |
| `SportsScoreDelay`, `GameReminders` | Display history and app-local reminder state. |
| `MainActivity`, `SportsPanel`, `SportsCalendarLoader`, `SportsScoreStrip` | Lifecycle, worker ownership, remote focus, presentation, and the handoff to the existing player. |

`LiveEvent` carries league/event identity, exactly two recognized teams, start
time, state, advertised networks, scores, records, logos, status, and supported
game situation details. Event keys include the league: IDs from separate
competitions must not collide. `LiveSportsSnapshot` records events, fetch time,
and leagues with successful scoreboard responses. `SportsGame` adds separate
collections for EPG broadcasts, exact channel-title matches, and unconfirmed
candidates; these collections must not be treated as interchangeable evidence.

States distinguish upcoming (`pre`), live (`in`), completed (`post`), and held or
uncertain (`hold`) events. A future or excessively old scoreboard item must not
be promoted to live. Unknown teams or malformed two-team competitions are
skipped rather than guessed.

## Schedule loading and failure behavior

Schedule requests use the public ESPN HTTPS scoreboard/team endpoints. They send
league, date, and team selection, not playlist credentials or channel lists.
The default schedule includes yesterday to retain games crossing midnight;
calendar requests translate the selected local day to the necessary Eastern
dates. Only enabled leagues are requested.

Requests use four workers, a four-second per-request timeout, and response limits
of 2 MiB for professional leagues or 6 MiB for college leagues. A normal schedule
load has a twelve-second aggregate budget; a calendar load has six seconds.
Parsing allows at most 500 events per response and eight competitions per event.
These limits are metadata budgets, not playback connection allowances.

Partial replies publish progressively without erasing pending leagues. A
completed refresh replaces returned leagues while retaining unavailable leagues;
retained live events become uncertain when a nonempty completed refresh cannot
confirm them. An entirely failed refresh preserves the previous snapshot.
Snapshots older than two minutes are not fresh, and the UI labels saved results
when the schedule is unavailable. Calendar requests debounce by 350 ms, reject
obsolete callbacks, retain up to eight in-memory date/league snapshots, and
refresh today's open calendar every minute.

Schedule persistence uses encrypted files through `SecureStore`. In-memory
merged schedules retain up to 2,048 events; serialized schedule snapshots retain
up to 1,024. A saved schedule is useful for browsing but cannot establish that a
provider stream works.

## Coverage, quality, and bounded discovery

The schedule remains browsable before playlist matching finishes. Matching uses
the shared guide index where available, with a cancellable local pass and
separate bounded provider EPG lookups. Current EPG must identify the requested
teams in the appropriate time window. An exact live channel title can supply
coverage without EPG, but replay/highlight titles, wrong dates, generic network
names, and positively conflicting current listings cannot confirm the game.

When actual matchup feeds are known, normal alternatives show those feeds.
Generic broadcaster suggestions remain explicitly unconfirmed fallback choices
only when no actual matchup feed is known. Automatic game selection requires
current confirmed coverage; manual stream choice remains available. Audio-only
and VOD entries are excluded. Sports preferences must not hide unrelated Guide
channels or interrupt current playback.

Resolution ranks before frame rate. FPS preferences break ties at the same
resolution; unknown FPS and lower-quality streams remain playable. Provider
quality labels and quality observed during actual playback remain distinct
evidence. Recent playback failures can demote alternatives without proving the
underlying matchup is absent. No background player probes are permitted.

Browse warming prioritizes the focused game, visible games, and up to two
followed-team games, with at most eight target games by default. Provider coverage
confirmation selects at most twelve channel targets within a 3.5-second budget
and caps each request at the remaining budget or one second. An already confirmed
feed can trigger a bounded higher-resolution EPG check; a generic UHD name alone
cannot displace confirmed HD coverage.

`SportsStreamCache` holds up to 128 session entries and no players. Context
includes source, generation, lineup, guide evidence, and favorites. Changed
ownership, game identity, relevant listings, or programme boundaries invalidate
cached evidence. Confirmed coverage can survive unrelated guide refreshes and
the ordinary two-minute retry timer; unresolved searches retry. Incomplete
matching must not become an automatic-play result, and an older worker must not
erase coverage already found by newer work.

## Scores, spoilers, and reminders

Score delay is a presentation setting from 0 to 300 seconds, with an optional
override for the playing channel. Cards, hero details, calendar, and the score
overlay use the same presentation path. Scores, clock/status, records, situation,
possession, and final state advance together from observed history. A cold or
insufficient history displays a waiting state rather than leaking current
scores. Delay does not change schedule matching, reminders, or video timing;
upcoming events and finals more than twelve hours after their start bypass it.
History is bounded to 1,024 games and twelve frames per game and clears if its
monotonic clock moves backward. Completed-score hiding and live-score hiding are
separate presentation preferences (on and off by default). Hidden live games keep
a team game's clock but drop the score, situation, and possession; a field event
or fight night drops its leader status too. Pre-game records stay; only a final
hides them.

Reminders are encrypted, app-local state for at most 64 upcoming events. They
use league/event identity, accept schedule corrections, avoid known postponed,
canceled, suspended, or delayed starts, and remember delivery to prevent repeats.
Completed reminders are removed; stale saved reminders are pruned after 48 hours.
They are foreground playback banners, not OS alarms or background notifications.
The banner waits for unobstructed playback, preserves playback, and restores
focus when dismissed. Scoreboard delay must not defer a reminder's actual start.

The optional score overlay shares schedule data and score presentation. Opening
it pins it until closed; explicit remote focus enables browsing. Tuning a live
game uses confirmed alternatives on the existing player, and leaving the overlay
cancels pending selection work. Final games route back to their league's Sports
details.

## Replays and recovery

A replay requires a completed game, a supported channel archive window, and a
historical programme matching both teams near the event start. Archive evidence
belongs to the exact provider channel, even when two variants share an XMLTV
identifier. A previous live match is a search hint, not proof that an archive
exists. Quality ranks replay choices but does not exclude an otherwise available
archive; playback rechecks expiration and the owning source's HTTP consent.

Playback asks the archive for the game within its listing (`SportsReplays.game`), since a
guide may list a two-hour match as a block of four hours or more: from five minutes before
the start, to ten minutes after the scores showed it end or, if that was not seen, a long
game of its sport plus a margin (15 minutes for soccer, an hour otherwise). A shorter
listing, one that starts after the game did (a delayed broadcast) and one for a race,
tournament or fight night keep their own times.

When no listing shows a completed game, a stream that carried it live (its guide
listing or a channel named for it) is its replay if the provider keeps catch-up
on that channel; another quality version of such a stream ("ESPN HD" for "4K:
ESPN UHD") counts too unless its own listing shows something else at the start.
The game's own times stand in for the listing: from its start to ten minutes
after the scores showed it end, or, if this session did not see it end, a long
game of its sport (four hours for the NFL, two and three-quarter hours for
soccer), so the viewer can scrub to the end. Live streams are known only for the
session, so ten minutes after a game is seen to finish its replay is saved with
the other confirmed replays and survives a restart. A channel's name alone, or a
broadcaster that merely could have shown the game, is never a replay.

Background replay discovery looks at the focused completed game first; then the
games on screen take turns, and each channel listing it reads is matched against
all of them, so no channel is asked twice. Channels are read in order of promise:
streams that carried the game live, other quality versions of those, the card's other
streams (a lead, matched only by a listing that shows the game), then the rest of the
archive. After three batches, or when the provider does not answer, the card reads "No
replay found yet" and the search goes on quietly; "Replay not found" means every channel
was read. A key, the first scoreboard or a rebuffering picture holds back the next batch
and never cancels the one under way. It reuses saved guide/history before requesting
metadata, runs two provider requests concurrently, and checks up to six channels
per batch within 3.5 seconds. Inventory search progresses across batches rather
than declaring later variants unavailable after the first shortlist. Histories
are cached for ten minutes, capped at 128 channel entries and 16,000 programmes.
Failures and timeouts remain incomplete and retry; they are not a confirmed
empty archive. Source, generation, or lineup replacement clears ownership, and
pause/close cancels work and rejects stale callbacks.

Automatic initial playback plans try at most three distinct eligible feeds.
Optional sustained-buffer recovery operates only on an actively playing live
game, with no on-demand playback or multiview session. It reuses the primary
player and chooses another confirmed, allowed feed. The configurable sustained
buffering threshold is bounded to 10–30 seconds; recovery allows at most three
switches per ten-minute window, with at least thirty seconds between switches,
and does not cycle through already tried feeds in that window.

## Verification and known limits

The JVM suites covering these contracts include `LiveSportsTest`,
`SportsCoverageTest`, `SportsResultsTest`, `SportsQualityPreferenceTest`,
`SportsStreamCacheTest`, `SportsBrowseWorkTest`, `SportsCalendarTest`,
`SportsScoreDelayTest`, `GameRemindersTest`, `SportsReplaysTest`,
`SportsReplayDiscoveryTest`, and `SportsBufferRecoveryTest`.

Isolated TV scenarios in `SpareDeviceTest` cover first-visit league selection,
large-slate focus and responsiveness, score delay across all surfaces, reminders,
multi-provider matching, cached game playback, replay return navigation,
RedZone, the pinned overlay, and same-player buffering recovery. Follow
[Testing](../TESTING.md) for required checks and fixture isolation.

Public scoreboard availability, team aliases, and provider EPG/archive accuracy
remain external limitations. Coverage means metadata evidence, not a successful
video connection, subscription entitlement, or guaranteed picture quality.
Synthetic tests do not validate real provider availability or hardware capacity.

## Change notes

- 2026-11-10: Recorded the existing Android Sports contracts from source and
  regression tests; no Sports behavior changed.
- 2026-11-29 (0.60.3, 0.61.0): The calendar opens under the Sports bar and
  lists the league(s) the bar marks. Hold OK on a league adds it to the shown
  league (Today, cards and calendar list the mix; Live now and My teams still
  span every enabled league). Thirteen `more` leagues (soccer, WNBA, PWHL, CFL,
  UFL, AFL) are offered but stay off until enabled; `SportsLeagues.standard` is
  the default and the "Main leagues" choice, and `addNewSportsLeagues` never adds
  a `more` league. While a game picked in Sports plays full screen, Up/Down open
  the games bar and Channel/Page +/- step through live games in the bar's order;
  a step opens the bar because a bar tune stops when the bar closes.
- 2026-11-30 (0.62.0): Races, golf and tennis (issue #9, part two). `SportsLeague.field`
  leagues (F1, INDY, NASCAR, PGA, LPGA, DPWT, ATP, WTA; all `more`, so off until enabled)
  parse with `LiveSports.fieldEvents`: one card per race weekend (its Race session) or
  tournament, whose single "team" is the event itself (`SportsEvents`, id carries the name like
  `SportsFighters`). `LiveEvent.end` carries a tournament's last day; golf's end date is the
  start of its final day. Status is the leaders, the winner, or the singles match on now.
  Matching treats `events` leagues (fights and field) alike: a listing or event channel must
  name the event (sponsor-free aliases such as "Qatar Grand Prix", "ATP Finals"). Field
  leagues have no team pages. Cricket stays out: no usable ESPN scoreboard.
- 2026-11-30 (0.62.3): The calendar fills its month (issue #16). `SportsCalendarPanel.monthShown`
  reports the month's days on every render; `SportsCalendarLoader.prefetch` loads them one at a
  time on a background thread, nearest the active day first, 250 ms apart (ESPN rejects date
  ranges for team leagues), into a 48-day cache that day requests reuse. Closing, a new month
  or `refill()` after a league change restarts or stops it.
- 2026-11-30 (0.62.6): Card banners run edge to edge (`GuideTheme.banner`, top corners like
  the card's) and take the teams' colors from their logos (`TeamColors.main`: 16×16, strongest
  hue, darkened by `TeamColors.banner`), cached per logo address; otherwise the league color.
- 2026-11-30 (0.63.0): 18 more `more` leagues (rugby union by ESPN league number, NRL,
  eight soccer competitions, NBL). `scripts/sports_world_teams.py` merges a rugby side across
  competitions (`rugby:<id>`), keys newer leagues' teams by ESPN number, names NRL clubs in
  full, and drops any alias another team already uses (`GUARDED`/`taken_names`, including
  cities and last words of names). `SportsLeague.rugby` counts halves and reads the undated
  board. The calendar loader reuses a prefetched day (≤30 min, not today) on a day request.
- 2026-12-01 (0.65.0): The Sports overlay (`SportsScoreStrip.liveGames`) lists games in
  progress and ones checking whether they still are; results stay in Sports. Its idle time is
  `gamesBarHideSeconds` (5–60 s or 0 for never; the old on/off maps to 8 or 0). With the bar
  on screen both arrows act on release, a hold re-enters or (when entered) closes it, and a
  release at least the long-press timeout after the press counts as a hold.
- 2026-12-02 (0.65.7): Calendar fill follow-up (issue #16). `SportsCalendarLoader.prefetch` posts on its own
  handler, since `cancel()` clears the day request's; `onStop` stops the fill and `onStart` refills the open month.
  Failed days get two retry rounds (3 s, 10 s; a round ends after three failures in a row), then
  `calendar-fill-status` names how many are missing and Refresh fills again.
- 2026-12-02 (0.67.1): Replay discovery takes turns and shares listings, and a final card no longer
  shows its loading bar for good (`SportsReplayDiscoveryTest`). Card searches wait for the picture
  behind Sports for ten seconds at most, then search only the saved guide until it recovers
  (`sportsCardsFindTheirStreamsBehindAPictureThatStalls`).
- 2026-12-03 (0.68.4): The grid clips its cards, so none is drawn over the spotlight.
