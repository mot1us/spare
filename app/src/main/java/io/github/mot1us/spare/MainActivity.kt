package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.text.CueGroup
import androidx.media3.common.Tracks
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView


/** Channels whose short EPG is fetched ahead of the visible guide rows. */
private const val EPG_READ_AHEAD_LIMIT = 200
private const val EPG_BACKGROUND_LIMIT = 4000
private const val EPG_BACKGROUND_GAP_MS = 120L

@UnstableApi
@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val workers = ActivityWorkers()
    private val imports = workers.pool("import", threads = 2, background = true)
    private val cacheWrites = workers.pool("cache", background = true, drain = true)
    private data class EpgSave(val guide: Guide, val catalog: PlaylistCatalog, val owners: List<Source>, val at: Long)
    private val epgWriter by lazy { LatestTask<EpgSave>(cacheWrites) { save -> save.owners.forEach { selected -> runCatching { store.cacheProgrammes(selected, save.catalog.extract(selected, save.guide).programmes, save.at) } } } }
    private var lastInputAt = 0L
    private val cadence = FrameCadence()
    private lateinit var sourceVideoFrames: SourceVideoFrames
    private lateinit var reminders: GameReminders
    private lateinit var reminderBanner: GameReminderBanner
    private lateinit var gameWatchPanel: GameWatchPanel
    private var reminderWatchReturnSports = false
    private var reminderGame: SportsGame? = null
    private var reminderPending: Pair<SportsGame, Long>? = null
    private var reminderCheckedAt = 0L
    private var reminderChecking = false
    private var reminderReturnFocus: View? = null
    private var reminderBackPressed = false
    private val hideReminder = Runnable { dismissGameReminder() }
    private var cachedStartup = false
    private var startupPlaybackPending = false
    private var startupInputAt = 0L
    private var additionalRestoreStarted = false
    private val restoringProgrammes = mutableSetOf<String>()
    private var availableUpdate: String? = null
    private var importTask: java.util.concurrent.Future<*>? = null
    private val epgWorkers = workers.pool("epg", threads = 3, background = true)
    // Ranking a very large lineup must never queue ahead of saved-guide or Sports work on the import thread.
    private val epgOrderWorker = workers.pool("epg-order", threads = 1, background = true)
    private var epgActive = 0
    private var epgBackgroundFor: List<Channel>? = null
    private var epgBackgroundOrder = emptyList<Channel>()
    private var epgBackgroundOrdering: List<Channel>? = null
    private var epgBackgroundCursor = 0
    private var epgBackgroundRequests = 0
    private var epgBackgroundFailures = 0
    private var epgBackgroundNotBefore = 0L
    private var epgSavePending = false
    private var epgSaveQuiet = false
    private fun cancelEpgSave() { handler.removeCallbacks(cacheEpg); epgSavePending = false }
    private val fetchBackgroundEpg = Runnable { pumpEpg() }
    private var epgWanted = emptyList<Channel>()
    /** Rows needed on screen now; the rest of epgWanted is background read-ahead. */
    private var epgUrgent = 0
    private var epgScrollDown = true
    private var epgAheadPausedUntil = 0L
    private val epgInFlight = mutableSetOf<String>()
    private val epgCheckedAt = mutableMapOf<String, Long>()
    private val epgDepth = mutableMapOf<String, Int>()
    private val epgErrors = mutableMapOf<String, String>()
    private val fetchVisibleEpg = Runnable { collectVisibleEpg() }
    private val cacheEpg = Runnable {
        epgSavePending = false
        val snapshot = guide; val observedAt = System.currentTimeMillis()
        // Another playlist can already have listings while this owner's saved EPG
        // is still being read. Never replace its disk cache with that partial view.
        val owners = enabledSources().filter { it.id in providerViews && it.id !in restoringProgrammes }
        if (::playlists.isInitialized && snapshot.channels.isNotEmpty() && snapshot.programmes.isNotEmpty()) epgWriter.submit(EpgSave(snapshot, playlists, owners, observedAt))
    }
    private data class EpgUpdate(val channel: Channel, val entries: List<Programme>, val at: Long, val background: Boolean = false)
    private val pendingEpg = linkedMapOf<String, EpgUpdate>()
    private var epgApplying = false
    private var epgApplyScheduled = false
    private val applyEpgUpdates = Runnable {
        epgApplyScheduled = false
        if (!closed && !epgApplying && pendingEpg.isNotEmpty()) {
            epgApplying = true
            val updates = pendingEpg.toMap(); pendingEpg.clear()
            val before = guide; val epoch = generation
            imports.execute {
                val programmes = LinkedHashMap(before.programmes)
                updates.values.forEach { update -> val key = before.key(update.channel); programmes[key] = GuideHistory.merge(programmes[key].orEmpty(), update.entries, update.channel.catchupDays, update.at) }
                handler.post {
                    epgApplying = false
                    if (!closed && epoch == generation) {
                        if (guide.programmes === before.programmes) {
                            guide = guide.copy(programmes = programmes)
                            // Save within 30 s of the first unsaved update you asked for. Background fill rewrites the whole
                            // encrypted guide, so it saves at most every 5 minutes (and when Spare stops) to keep playback smooth.
                            val quiet = updates.values.all { it.background }
                            if (epgSavePending && epgSaveQuiet && !quiet) cancelEpgSave()
                            if (!epgSavePending) { epgSavePending = true; epgSaveQuiet = quiet; handler.postDelayed(cacheEpg, if (quiet) 300000 else 30000) }
                            if (guideVisible) adapter.refreshRows()
                            library.historyGuideChanged()
                            if (guideVisible && sportsVisible) scheduleSports() else (if (guideVisible) focused ?: current else current)?.let(::showInfo)
                            if (details.isVisible) refreshDetails()
                        } else updates.forEach { (id, update) -> if (id !in pendingEpg) pendingEpg[id] = update }
                    }
                    scheduleEpgApply()
                }
            }
        }
    }
    private var epgApplyAt = 0L
    /** Visible rows apply within 120 ms; background fills batch for a few seconds to keep the guide smooth. */
    private fun scheduleEpgApply(delay: Long = 120) {
        if (closed || pendingEpg.isEmpty()) return
        val at = android.os.SystemClock.uptimeMillis() + delay
        if (epgApplyScheduled && epgApplyAt <= at) return
        handler.removeCallbacks(applyEpgUpdates); epgApplyScheduled = true; epgApplyAt = at
        handler.postDelayed(applyEpgUpdates, delay)
    }
    private lateinit var refreshBar: ProgressBar
    private var refreshRetryAt = 0L
    private var launchRefreshPending = false
    private val playbackWarmup = PlaybackWarmup()
    private fun backgroundPlaybackReady(): Boolean = (current == null && onDemand == null) || playbackWarmup.ready(
        playbackToken, android.os.SystemClock.elapsedRealtime(), started && firstFrame && player.isPlaying, player.totalBufferedDuration)
    private fun bulkRefreshReady(): Boolean {
        if (onDemand != null || multiview.active || searchPanel.isVisible || library.opened || guideVisible && sportsVisible) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastInputAt < 3000) return false
        return current == null || playbackWarmup.ready(playbackToken, now, started && firstFrame && player.isPlaying, player.totalBufferedDuration, 30000, 15000, 60000)
    }
    private fun warmBrowseWhileIdle() {
        if (!started || current == null || !firstFrame || !player.isPlaying || player.totalBufferedDuration < 5000 ||
            guideVisible || details.isVisible || demandControls.isVisible || scoreStrip.isVisible || settingsPanel?.opened == true ||
            playbackLoading.isVisible || loadingPanel.isVisible || enabledSources().any { PlaylistRefresh.running(it.id) } ||
            !bulkRefreshReady()) {
            idleBrowse.pause()
            return
        }
        val selected = sources.firstOrNull { it.id == browsePlaylist && it.enabled } ?: source
        idleBrowse.step(selected, if (store.sportsLeaguesChosen) store.sportsLeagues.sorted() else emptyList())
    }
    private fun updateRefreshIndicator() { if (::refreshBar.isInitialized) refreshBar.isVisible = guide.channels.isEmpty() && (playlistLoading.isNotEmpty() || enabledSources().any { PlaylistRefresh.running(it.id) }) }

    private val ownRefreshes = mutableSetOf<Source>()
    private var mergeEpoch = 0
    private var deferredRefresh: PlaylistRefresh.Result? = null
    private val refreshTick = object : Runnable {
        override fun run() {
            if (closed) return
            resumeStartupPlayback()
            if (settingsPanel?.opened == true) sources.forEach { value -> settingsPanel?.findViewWithTag<TextView>("refresh-status:${value.id}")?.text = refreshSummary(value) }
            val selected = source
            checkGameReminders()
            syncScoreStrip()
            if (sportsVisible && guideVisible) syncReplayDiscovery()
            enabledSources().filter { it.id != selected?.id }.forEach { refreshAdditional(it) }
            if (selected != null) {
                val busy = PlaylistRefresh.running(selected.id)
                updateRefreshIndicator()
                if (busy && guide.channels.isEmpty()) { loadingPanel.visibility = View.VISIBLE; loadingText.text = PlaylistRefresh.stage(selected.id) }
                if (!busy && started && System.currentTimeMillis() >= refreshRetryAt) autoRefresh(selected, false)
            }
            warmBrowseWhileIdle()
            warmSportsWhileIdle()
            handler.postDelayed(this, 1000)
        }
    }
    private val sportsWorker = workers.pool("sports")
    private val sportsDestinationWorker = workers.pool("destinations", background = true)
    /** Reading event channel names is up to 25 provider requests; guide scans must not queue behind it. */
    private val eventNamesWorker = workers.pool("event-names", background = true)
    private val sportsScheduleDisk = workers.pool("schedule-cache", background = true)
    private var sportsDestinationTask: java.util.concurrent.Future<*>? = null
    internal var redZoneLoader: (Guide, GuideFilters, Map<String, VideoInfo>, Long) -> List<Channel> = { snapshot, profile, quality, now -> redZoneCache.find(snapshot, profile, quality, now) }
    private val sportsMatchWorker = workers.pool("sports-match")
    private val sportsStreamCache = SportsStreamCache()
    private val redZoneCache = SportsDestinations.RedZoneCache()
    private val sportsWarmWorker = workers.pool("sports-warm")
    private val sportsLocalWarmWorkers = workers.pool("sports-local-warm", threads = 2, background = true)
    private var sportsWarmTask: java.util.concurrent.Future<*>? = null
    private var sportsWarmActive = emptySet<String>()
    private var sportsWarmPending = false
    private var sportsWarmEpoch = 0
    private var sportsWarmGames = emptyList<SportsGame>()
    private var sportsUpgradeKeys = emptySet<String>()
    private var sportsWarmPriority: SportsGame? = null
    private val sportsWarmAttempted = mutableMapOf<String, Long>()
    private val sportsStreamSummaries = mutableMapOf<String, String>()
    private val warmSportsStreams = Runnable { prefetchSportsStream() }
    private data class GameStreams(val game: SportsGame, val channels: List<Channel>)
    private var sportsResults: GameStreams? = null
    private lateinit var scoreStrip: SportsScoreStrip
    private var scoreStripOpen = false
    private var scoreStripEntryPressed = false
    /** A game Up/Down switched to while the games bar was closed; its stream search ends if the guide or details open. */
    private var quickGameStep: String? = null
    private var scoreStripLoading: String? = null
    private var scoreStripSnapshot: LiveSportsSnapshot? = null
    private var scoreStripPreferences = ""
    private var scoreStripRefreshAt = 0L
    private var watchingRedZone = false
    private var redZoneAutoPending = false
    private var watchingSports: GameStreams? = null
    /** Watch from start in progress, and the game's streams to restore when it goes back to live. */
    private var startOver: StartOver? = null
    private var startOverStreams: GameStreams? = null
    private var startOverTask: java.util.concurrent.Future<*>? = null
    private var sportsPlaybackPlan: SportsPlaybackPlan? = null
    private val sportsLookupWorkers = workers.pool("sports-lookup", threads = 2)
    // From start has its own worker: on the import pool it waited behind a Library import, which can run for minutes.
    private val startOverWorker = workers.pool("start-over")
    private val siblingWorker = workers.pool("channel-versions")
    private var sportsMatchTask: java.util.concurrent.Future<*>? = null
    private var pendingSportsTune: String? = null
    private var sportsCalendar: SportsCalendarPanel? = null
    private var calendarSchedule: SportsCalendarLoader? = null
    private var calendarSnapshot = LiveSportsSnapshot.EMPTY
    internal var calendarSportsLoader: (java.time.LocalDate, Set<String>) -> LiveSportsSnapshot = { day, leagues -> SportsSchedule.load(emptySet(), requestedDate = day, enabledLeagues = leagues, calendarOnly = true) }
    /** Settings was opened by the cog in Sports. */
    private var settingsFromSports = false
    private var sportsPreferencesChanged = false
    private var sportsTask: java.util.concurrent.Future<*>? = null
    private var sportsMatchEpoch = 0
    private var sportsEpoch = 0
    private var sportsVisible = false
    private var sportsTeam: String? = null
    private var sportsBrowseLeague: String? = null
    /** Leagues Hold OK added to [sportsBrowseLeague] (issue #8); Live now and My teams keep spanning every league. */
    private var sportsMixLeagues: Set<String> = emptySet()
    /** The leagues Today and the calendar list: the selected league plus the mix; null spans every league. */
    private fun sportsLeagueFilter(): Set<String>? = sportsBrowseLeague?.let { league -> setOf(league) + sportsMixLeagues.filter { it in store.sportsLeagues } }
    private var onboarding: OnboardingPanel? = null
    private var onboardingTune: Channel? = null
    private var guideSolid = false
    private var sportsRenderPending = false
    private var sportsComputing = false
    private var sportsDirty = false
    private var sportsReplayGame: SportsGame? = null
    private val replayCache = linkedMapOf<String, Pair<Long, List<SportsReplay>>>()
    private var replayDiscovery: SportsReplayDiscovery? = null
    private var replayGames = emptyList<SportsGame>()
    private fun syncReplayDiscovery() {
        if (!::sportsPanel.isInitialized || !::player.isInitialized) return
        val active = !closed && started && sportsVisible && guideVisible && !sportsPanel.watching && !multiview.active
        if (!active) { replayDiscovery?.pause(); return }
        // A key, the first scoreboard or a rebuffering picture holds the next batch back. Cancelling the one under way lost
        // its results every time, and finals stayed on their loading bar.
        if (pictureNeedsRoom() || liveSportsChecking && liveSports.leagues.isEmpty() || sportsExtrasDelay() > 0L) { replayDiscovery?.hold(); return }
        val discovery = replayDiscovery ?: SportsReplayDiscovery({ sourceId, epoch, game, choices, _ ->
            if (!closed && source?.id == sourceId && generation == epoch) {
                rememberSportsReplays(game, choices)
                SportsReplays.best(choices, videoInfo, favorites)?.let { sportsPanel.confirmReplay(game, it) }
                replayDiscovery?.let { sportsPanel.updateReplayDiscovery(it.checkingKey, it.checkedKeys, it.triedKeys) }
                if (choices.isNotEmpty()) scheduleSports()
            }
        }, { checking -> if (!closed) sportsPanel.updateReplayDiscovery(checking, replayDiscovery?.checkedKeys.orEmpty(), replayDiscovery?.triedKeys.orEmpty()) }, load = { fallback, channel, timeout -> Catchup.load(owner(channel) ?: fallback, channel, timeout) }, canLoad = { _, channel -> owner(channel)?.let { it.enabled && it.kind == "xtream" } == true }, knownFeeds = { game -> source?.let { liveFeeds(it.id, generation, game) }.orEmpty() }, leads = { game -> source?.let { liveLeads(it.id, generation, game) }.orEmpty() }, finished = { sportsFinishedAt[it.key] }).also { replayDiscovery = it }
        discovery.update(source, generation, guide, SportsBrowseWork.plan(replayGames, sportsPanel.visibleGameKeys(), selectedGame, store.followedTeams).near, selectedGame, active)
    }

    private var pictureRoomSince = 0L
    /**
     * The picture behind Sports is starting or rebuffering, so searches wait, for ten seconds at most: a dead or stalling
     * channel there used to hold every card back for as long as it struggled.
     */
    private fun pictureNeedsRoom(): Boolean {
        val busy = player.playbackState == Player.STATE_BUFFERING || current != null && player.playbackState == Player.STATE_READY && !firstFrame
        if (!busy) { pictureRoomSince = 0L; return false }
        val now = android.os.SystemClock.elapsedRealtime()
        if (pictureRoomSince == 0L) pictureRoomSince = now
        return now - pictureRoomSince < PICTURE_ROOM_MS
    }
    private var sportsChannels = emptyList<Channel>()
    private var selectedGame: SportsGame? = null
    private var sportsBackoffUntil = 0L
    private var sportsFailures = 0
    private val sportsForcedEpg = mutableSetOf<String>()
    private val renderSports = Runnable { sportsRenderPending = false; refreshSports() }
    private var liveSports = LiveSportsSnapshot.EMPTY
    private var epgOrderNetworks: Set<String> = emptySet()
    /** Networks of games on now or starting within six hours, from the scoreboard. */
    private fun sportsNetworks(): Set<String> {
        val now = System.currentTimeMillis()
        return liveSports.events.filter { it.state == "in" || it.state == "pre" && it.start in now..now + 6 * 3600000L }.flatMap { it.networks }.toSet()
    }
    /** New games on the scoreboard: fetch the listings of the channels carrying them next (already fresh ones are skipped). */
    private fun reorderEpgForGames() {
        if (sportsNetworks() == epgOrderNetworks) return
        epgBackgroundFor = null; handler.removeCallbacks(fetchBackgroundEpg); handler.post(fetchBackgroundEpg)
    }
    private var liveSportsChecking = false
    private var liveSportsAgain = false
    private var liveSportsAttempt = 0L
    /** Quick retries left after a scoreboard load that missed the league on screen (a busy TV or network can miss the deadline). */
    private var liveSportsQuickRetries = SPORTS_QUICK_RETRIES
    private val retryLiveSports = Runnable { if (started && !closed && sportsVisible && guideVisible) checkLiveSports(force = true) }
    private var liveSportsRequest = 0
    private var liveSportsDay: java.time.LocalDate? = null
    private var liveSportsTeamScope: String? = "today"
    private var liveSportsTask: java.util.concurrent.Future<*>? = null
    private val liveSportsWorker = workers.pool("live-sports")
    private val delayedScores = SportsScoreDelay()
    private var observedScores: LiveSportsSnapshot? = null
    private var scoreDelayPlayingKey: String? = null
    /** When a game in play was next seen finished: a replay without a listing ends there instead of at a long guess. */
    private val sportsFinishedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun noteFinishedGames(before: LiveSportsSnapshot?, after: LiveSportsSnapshot) {
        fun key(event: LiveEvent) = if (event.league.isNotBlank() && event.id.isNotBlank()) "${event.league}:${event.id}" else event.id
        val playing = before?.events.orEmpty().filter { it.state == "in" }.mapTo(hashSetOf(), ::key)
        // Only from scores checked a few minutes apart: an old snapshot would date the end hours late.
        if (playing.isEmpty() || after.checked - before!!.checked !in 0..15 * 60000L) return
        val ended = after.events.filter { it.state == "post" && key(it) in playing }.mapTo(hashSetOf(), ::key).filter { sportsFinishedAt.putIfAbsent(it, after.checked) == null }
        while (sportsFinishedAt.size > 256) sportsFinishedAt.remove(sportsFinishedAt.keys.first())
        val selected = source ?: return
        if (ended.isEmpty()) return
        // Keep the streams that carried each game: the live search's cache lasts only while its lineup does. Ten minutes
        // after the end, their catch-up is saved as the game's replay, so its card offers one even after a restart.
        val owner = "${selected.id}:$generation"
        SportsSchedule.games(after, guide, null, favorites, System.currentTimeMillis(), matchChannels = false).filter { it.key in ended }.forEach { game ->
            sportsStreamCache.replayFeeds(selected.id, generation, game).takeIf { it.isNotEmpty() }?.let { sportsFinishedFeeds[game.key] = owner to it }
            sportsStreamCache.replayLeads(selected.id, generation, game).takeIf { it.isNotEmpty() }?.let { sportsFinishedLeads[game.key] = owner to it }
        }
        while (sportsFinishedLeads.size > 64) sportsFinishedLeads.remove(sportsFinishedLeads.keys.first())
        while (sportsFinishedFeeds.size > 64) sportsFinishedFeeds.remove(sportsFinishedFeeds.keys.first())
        handler.removeCallbacks(keepFinishedReplays); handler.postDelayed(keepFinishedReplays, FINISHED_REPLAY_DELAY_MS + 60000L)
    }
    private val sportsFinishedFeeds = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Set<String>>>()
    /** Streams that carried [game] live: from the live search, or kept when it was seen to finish. */
    private fun liveFeeds(sourceId: String, sourceGeneration: Int, game: SportsGame): Set<String> =
        sportsStreamCache.replayFeeds(sourceId, sourceGeneration, game) +
            sportsFinishedFeeds[game.key]?.takeIf { it.first == "$sourceId:$sourceGeneration" }?.second.orEmpty()
    private val sportsFinishedLeads = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Set<String>>>()
    /** The other streams [game]'s card found while it was live. */
    private fun liveLeads(sourceId: String, sourceGeneration: Int, game: SportsGame): Set<String> =
        sportsStreamCache.replayLeads(sourceId, sourceGeneration, game) +
            sportsFinishedLeads[game.key]?.takeIf { it.first == "$sourceId:$sourceGeneration" }?.second.orEmpty()
    private val keepFinishedReplays = Runnable {
        val selected = source ?: return@Runnable
        val snapshot = guide; val epoch = generation; val now = System.currentTimeMillis(); val owner = "${selected.id}:$epoch"
        val due = sportsFinishedFeeds.filter { (key, value) ->
            value.first == owner && now - (sportsFinishedAt[key] ?: now) >= FINISHED_REPLAY_DELAY_MS && "$owner:$key" !in replayCache
        }
        if (due.isEmpty()) return@Runnable
        val games = SportsSchedule.games(liveSports, snapshot, null, favorites, now, matchChannels = false).filter { it.key in due && it.state == "post" }
        sportsDestinationWorker.execute {
            val found = games.associateWith { game ->
                SportsReplays.fromFeeds(game, snapshot.channels, due.getValue(game.key).second, { snapshot.programmes[snapshot.key(it)].orEmpty() }, sportsFinishedAt[game.key], now)
            }.filterValues { it.isNotEmpty() }
            handler.post {
                if (closed || generation != epoch || source?.id != selected.id) return@post
                found.forEach { (game, choices) -> if ("$owner:${game.key}" !in replayCache) rememberSportsReplays(game, choices) }
                due.keys.forEach { sportsFinishedFeeds.remove(it) }
                if (found.isNotEmpty() && sportsVisible) scheduleSports()
            }
        }
    }
    private fun rememberScores(snapshot: LiveSportsSnapshot) {
        if (observedScores !== snapshot && snapshot.fresh(System.currentTimeMillis())) {
            noteFinishedGames(observedScores, snapshot)
            observedScores = snapshot; delayedScores.observe(snapshot, android.os.SystemClock.elapsedRealtime())
        }
    }
    private fun scoreDelayKey(channel: Channel) = "${owner(channel)?.id.orEmpty()}:${channel.nativeId}"
    private fun presentScore(game: SportsGame): SportsGame {
        val playing = watchingSports?.game?.key ?: scoreDelayPlayingKey
        val seconds = if (game.key == playing) current?.let { store.channelScoreDelay(scoreDelayKey(it)) } ?: store.sportsScoreDelay else store.sportsScoreDelay
        return delayedScores.display(game, seconds, android.os.SystemClock.elapsedRealtime())
    }
    private val scoreDelayTick = object : Runnable {
        override fun run() {
            if (!started || closed) return
            scoreDelayPlayingKey = if (onDemand == null) playbackGame()?.game?.key else null
            if (sportsVisible && guideVisible) { sportsPanel.refreshScores(); selectedGame?.let(::renderGameInfo) }
            if (::scoreStrip.isInitialized && scoreStrip.isVisible) scoreStrip.refreshScores()
            sportsCalendar?.takeIf { it.opened }?.refreshScores()
            scheduleScoreDelay()
        }
    }
    private fun scheduleScoreDelay() {
        handler.removeCallbacks(scoreDelayTick)
        if (!started || closed || store.sportsScoreDelay == 0 && (current?.let { store.channelScoreDelay(scoreDelayKey(it)) } ?: 0) == 0) return
        scoreDelayPlayingKey = if (onDemand == null) playbackGame()?.game?.key else null
        if (sportsVisible && guideVisible || ::scoreStrip.isInitialized && scoreStrip.isVisible || sportsCalendar?.opened == true) handler.postDelayed(scoreDelayTick, 1000)
    }
    private fun scoreDelayChanged() {
        scoreStripPreferences = ""; scoreDelayPlayingKey = if (onDemand == null) playbackGame()?.game?.key else null
        sportsPanel.refreshScores(); if (::scoreStrip.isInitialized) scoreStrip.refreshScores(); sportsCalendar?.refreshScores()
        if (sportsVisible && guideVisible) selectedGame?.let(::renderGameInfo)
        scheduleScoreDelay()
    }
    private val reminderWorker = workers.pool("reminder")
    /** One more scoreboard reply for the load in progress (tests feed these directly). */
    internal fun publishSportsPartial(snapshot: LiveSportsSnapshot) = publishSportsSchedule(snapshot, liveSportsDay, liveSportsRequest)
    private fun publishSportsSchedule(snapshot: LiveSportsSnapshot, day: java.time.LocalDate?, request: Int, cached: Boolean = false) {
        if (snapshot.events.isEmpty() && snapshot.leagues.isEmpty()) return
        handler.post {
            if (!closed && request == liveSportsRequest && liveSportsDay == day && (!cached || liveSports.leagues.isEmpty())) {
                liveSports = liveSports.mergeRefresh(snapshot); rememberScores(liveSports); scheduleSports(); updateScoreStrip(); reorderEpgForGames()
                Diagnostics.sports("${if (cached) "Saved schedule" else "Scoreboard reply"} · ${snapshot.events.size} games · ${snapshot.leagues.size} leagues done")
            }
        }
    }
    internal var liveSportsLoader: () -> LiveSportsSnapshot = {
        val day = liveSportsDay; val request = liveSportsRequest; val file = "sports-schedule-${day ?: "default"}.enc"
        // Disk restore and persistence must never hold up the first scoreboard reply.
        sportsScheduleDisk.execute {
            runCatching { (store.read(file) ?: if (day == null) store.read("sports-schedule.enc") else null)?.let { SportsSchedule.from(org.json.JSONObject(it.toString(Charsets.UTF_8))) } }.getOrNull()
                ?.let { publishSportsSchedule(it, day, request, cached = true) }
        }
        // Followed teams' own schedules give My teams its week and let a league lead with a team that does not play today.
        // Live now needs only the scoreboards.
        val followed = if (liveSportsTeamScope == "live") emptySet() else store.followedTeams + listOfNotNull(liveSportsTeamScope?.takeIf { it in SportsCatalog.byId })
        SportsSchedule.load(followed, requestedDate = day, enabledLeagues = store.sportsLeagues, priorityLeague = sportsBrowseLeague,
            partial = { publishSportsSchedule(it, day, request) }).also { snapshot ->
            if (snapshot.leagues.isNotEmpty() && !closed) sportsScheduleDisk.execute { runCatching { store.write(file, SportsSchedule.json(snapshot).toString().toByteArray()) } }
        }
    }

    private val pollLiveSports = Runnable { if (started && (sportsVisible && guideVisible || ::scoreStrip.isInitialized && scoreStrip.isVisible)) { checkLiveSports(); scheduleSports() } }
    private lateinit var idleBrowse: IdleBrowse
    private lateinit var library: LibraryController
    private lateinit var libraryButton: Button
    private lateinit var demandControls: OnDemandControls
    /** Playback of a title from a Jellyfin server is reported to it, so its resume points and Next up stay in step. */
    private var jellyfinReport: Jellyfin.Report? = null
    private var jellyfinStarted = false
    private val jellyfinReports = workers.pool("jellyfin", background = true, drain = true)
    private fun reportJellyfin(work: (Jellyfin.Report) -> Unit) { val report = jellyfinReport ?: return; jellyfinReports.execute { runCatching { work(report) } } }
    private var versionPicker: VersionPicker? = null
    private var versionLookup: java.util.concurrent.Future<*>? = null
    private var lastVersionIssue = ""
    private var lastDropAt = 0L
    private var stableVersionUrl: String? = null
    private val confirmPlayback = Runnable {
        val item = onDemand
        if (item != null && started && firstFrame && player.isPlaying && unplayableAudio.isBlank() && stableVersionUrl == item.url) {
            library.recordPlayback(item, jellyfinReport, good = true)
        }
    }
    private fun playbackTrouble(reason: String, failed: Boolean = false) {
        if (reason != lastVersionIssue) Diagnostics.playbackIssue(reason)
        lastVersionIssue = reason
        if (failed && ::library.isInitialized) onDemand?.let { library.recordPlayback(it, jellyfinReport, good = false) }
    }
    private fun versionPosition(): Long = if (firstFrame && player.playbackState != Player.STATE_IDLE)
        player.currentPosition.coerceAtLeast(0L) else demandPosition
    private fun showPlaybackVersions() {
        val currentItem = onDemand?.takeIf { it.kind == "movie" || it.kind == "episode" } ?: return
        if (!started || isFinishing || versionPicker != null) return
        val picker = VersionPicker(this, currentItem.title, demandSource(currentItem, lastVideoInfo?.label().orEmpty()),
            library.versionMemory) { copy, alternatives ->
            if (started && onDemand === currentItem) {
                val selected = owner(copy.item)
                if (selected == null || !selected.enabled || !Network.allowed(copy.item.url, selected.allowHttp)) {
                    toast("This copy is no longer available")
                } else {
                    val position = versionPosition()
                    val paused = demandPaused
                    library.selectCopy(currentItem, copy, alternatives)
                    journal(PlaybackJournal.Event.VERSION_SWITCH)
                    playOnDemand(copy.item, position, null, paused = paused)
                }
            }
        }
        versionPicker = picker
        val fromControls = demandControls.isShown && !retryPanel.isShown
        if (fromControls) demandControls.visibility = View.GONE
        handler.removeCallbacks(hideDemandControls)
        picker.setOnDismissListener {
            if (versionPicker === picker) {
                versionLookup?.cancel(true); versionLookup = null; versionPicker = null
                if (started && onDemand === currentItem && fromControls && !retryPanel.isShown && !library.opened) {
                    refreshDemandControls(); demandControls.reveal()
                    demandControls.versions.requestFocus()
                    if (player.isPlaying) handler.postDelayed(hideDemandControls, 8000)
                }
            }
        }
        picker.at(versionPosition())
        picker.show()
        versionLookup = library.playbackCopies(currentItem, jellyfinReport) { found, done, partial ->
            if (versionPicker === picker && picker.isShowing && onDemand === currentItem) picker.offer(found, done, partial)
        }
    }
    private var onDemand: OnDemand? = null
        set(value) {
            if (value !== field) versionPicker?.dismiss()
            if (value?.url != field?.url && jellyfinReport != null) { if (jellyfinStarted) { val position = demandPosition; reportJellyfin { Jellyfin.stopped(it, position) } }; jellyfinReport = null }
            field = value
            if (value != null && jellyfinReport == null) Jellyfin.report(value.url)?.let { jellyfinReport = it; jellyfinStarted = false }
        }
    private var jellyfinServers = emptyList<Source>()
    private var copyingWatchlist = false
    private var demandPosition = 0L
    private var demandPaused = false
    private var demandSavedAt = 0L
    private var demandSubtitleMode: String? = null
    private val hideDemandControls = Runnable { if (versionPicker == null) demandControls.hideAnimated() }
    private val demandTick = object : Runnable {
        override fun run() { if (!closed && onDemand != null && started) { versionPicker?.at(versionPosition()); if (demandControls.isShown) refreshDemandControls(); if (android.os.SystemClock.elapsedRealtime() - demandSavedAt >= 10000) { saveDemandProgress(); demandSavedAt = android.os.SystemClock.elapsedRealtime() }; handler.postDelayed(this, 1000) } }
    }
    private lateinit var sportsPanel: SportsPanel
    private var settingsPanel: SettingsPanel? = null
    private var themeEditor: ThemeEditor? = null
    private var localEditor: LocalChannelsEditor? = null
    private val updateAppearance = Runnable { if (!closed) applyTheme() }
    private var settingsReturnGuide = true
    private var settingsReturnLibrary = false
    private lateinit var timeline: LinearLayout
    private lateinit var nowButton: Button
    private lateinit var guideMode: Button
    private lateinit var sportsMode: Button
    private lateinit var categoryHeading: TextView
    private lateinit var favoriteFeedback: TextView
    private val hideFavoriteFeedback = Runnable { favoriteFeedback.animate().alpha(0f).setDuration(150).withEndAction { favoriteFeedback.visibility = View.GONE }.start() }
    private val guideTimeline = GuideTimeline()
    private lateinit var logos: LogoLoader
    private lateinit var store: SecureStore
    private lateinit var updater: Updater
    private lateinit var player: ExoPlayer
    private lateinit var multiview: Multiview
    private lateinit var video: PlayerView
    @Volatile private var measuredFrameRate = 0f
    @Volatile private var decoderFrameRate = 0f
    @Volatile private var videoDecoderName = ""
    @Volatile private var audioDecoderName = ""
    /** How the playing sound leaves this box (see [AudioOutput.route]); blank until audio starts. */
    @Volatile private var audioRoute = ""
    private var unplayableAudio = ""
    private var unplayableNoted = -1
    private fun audioWarning() = if (unplayableAudio.isEmpty()) "" else "No sound · This TV can’t play $unplayableAudio audio."
    /** The report keeps the last stream's sound, so it can be read after the stream has stopped. */
    private fun noteSound() {
        val title = onDemand?.title ?: current?.name ?: return
        Diagnostics.lastSound = "$title · ${AudioOutput.tracks(player.currentTracks)}" + audioRoute.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    }
    private fun noteUnplayableAudio(tracks: Tracks) {
        noteSound()
        val name = AudioOutput.unplayable(tracks).orEmpty()
        if (unplayableAudio != name) {
            unplayableAudio = name
            if (onDemand == null) {
                if (details.isShown) details.message(audioWarning())
                if (nowPlaying.isShown) nowPlaying.message(audioWarning())
            } else if (demandControls.isShown) refreshDemandControls()
        }
        if (name.isEmpty() || unplayableNoted == playbackToken || (current == null && onDemand == null)) return
        unplayableNoted = playbackToken
        Diagnostics.action("No sound · ${onDemand?.title ?: current?.name} has $name audio, which this box cannot play")
        if (onDemand?.kind in setOf("movie", "episode")) {
            playbackTrouble("This TV can’t play $name audio. Try a different version.", failed = true)
        } else if (started && !pageInFront() && !multiview.active && !retryPanel.isVisible) {
            // Only reveal the warning on the picture it belongs to. Details keeps it available later.
            if (onDemand == null) {
                if (!nowPlaying.isShown) showNowPlaying()
            } else if (!demandControls.isShown) showDemandControls()
        }
    }
    /** Whether the TV's video hardware is timing frames for the current stream (Media3 may decline for some tracks). */
    private fun tunneled() = ::player.isInitialized && player.isTunnelingEnabled
    /** Ask for tunneled playback on the main player, except while multiview shares the screen with other players. */
    private fun applyTunneling() {
        val selector = player.trackSelector as? androidx.media3.exoplayer.trackselection.DefaultTrackSelector ?: return
        val wanted = store.tunneledPlayback && !multiview.active
        if (selector.parameters.tunnelingEnabled != wanted) selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(wanted))
    }
    private val presentationStalls = PresentationStalls()
    /** The picture stalled twice with video buffered: switch off tunneled playback first, then frame-rate matching, for good on this box. */
    private fun presentationStalled() {
        when {
            tunneled() -> { Diagnostics.hiccup("Tunneled playback switched off: the picture stalled with video buffered", player.totalBufferedDuration); tunnelingFailed() }
            store.frameRateMatching -> {
                Diagnostics.hiccup("Frame-rate matching switched off: the picture stalled with video buffered", player.totalBufferedDuration)
                store.frameRateMatching = false; store.frameRateMatchingStalled = true; frameRates.enabled = false
            }
        }
    }
    /** Tunneled playback did not start a stream on this TV: switch it off for good and try the stream again normally. */
    private fun tunnelingFailed(): Boolean {
        if (!tunneled()) return false
        store.tunneledPlayback = false; store.tunnelingFailed = true; applyTunneling()
        playAttempt(PlaybackPhase.RECONNECTING); return true
    }
    private var tunnelRateToken = -1
    /** With tunneling no per-frame callback arrives, so frame-rate matching reads the stream's own header once per stream. */
    private fun observeTunneledRate() {
        if (!tunneled() || !firstFrame || multiview.active || tunnelRateToken == playbackToken) return
        val format = player.videoFormat ?: return
        tunnelRateToken = playbackToken
        val header = if (format.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_H264) AvcHeader.read(format.initializationData.toMutableList()) else AvcHeader.Info()
        scanEvidence = if (header.known) (if (header.interlaced) "SPS interlaced" else "SPS progressive") else if (VideoRate.interlaced(format)) "MPEG-2 interlaced" else "unknown"
        val info = VideoRate.observation(format, 0f, 0f, header, sourceVideoFrames.rate(playbackToken))
        if (info.fps > 0) frameRates.observe(info.fps, info.evidence in setOf("input timestamps", "SPS timing"))
        val size = player.videoSize
        val width = info.width.takeIf { it > 0 } ?: size.width; val height = info.height.takeIf { it > 0 } ?: size.height
        if (width > 0 && height > 0) recordVideo(info.copy(width = width, height = height))
    }
    /** Hardware decoders run on the video chip; a software one competes with the app for the processor. */
    private val hardwareDecoders by lazy { runCatching { android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos.associate { it.name to (Build.VERSION.SDK_INT < 29 || it.isHardwareAccelerated) } }.getOrDefault(emptyMap()) }
    private fun decoderLabel(): String {
        val name = videoDecoderName.ifBlank { return "Decoder not started" }
        val speed = (sourceVideoFrames.operatingRate.takeIf { it > 0 }?.let { " · asked for ${it.toInt()} fps" } ?: " · speed from stream") +
            when { tunneled() -> " · tunneled (the TV times frames; drops are not counted)"; store.tunneledPlayback -> " · not tunneled (declined for this stream)"; else -> " · not tunneled" }
        return "Decoder $name · " + when (hardwareDecoders[name]) { true -> "hardware"; false -> "SOFTWARE"; null -> "type unknown" } + speed
    }
    @Volatile private var scanEvidence = "unknown"
    private lateinit var frameRates: FrameRates
    private lateinit var root: FrameLayout
    private lateinit var guidePanel: LinearLayout
    private lateinit var channelInfo: TextView
    private lateinit var programmeInfo: TextView
    private lateinit var upNextInfo: TextView
    private lateinit var status: TextView
    private lateinit var times: TimeRuler
    private lateinit var previewCaption: TextView
    private lateinit var nowPlaying: NowPlayingBanner
    private lateinit var list: RecyclerView
    private lateinit var adapter: GuideAdapter
    private lateinit var sidebar: RecyclerView
    private lateinit var sidebarAdapter: SidebarAdapter
    private var pendingCategory: GuideSection? = null
    private val previewCategory = Runnable {
        val section = pendingCategory
        pendingCategory = null
        if (section != null && store.guideAutoCategories && guideVisible && !sportsVisible && started &&
            settingsPanel?.opened != true && !library.opened && !searchPanel.isVisible && sidebar.findFocus()?.tag == section.key)
            selectGuideCategory(section, enter = false)
    }
    private lateinit var filterInfo: TextView
    private lateinit var remoteHint: TextView
    private lateinit var emptyInfo: TextView
    private lateinit var loadingPanel: LinearLayout
    private lateinit var loadingText: TextView
    private lateinit var loadingBar: TuningBar
    private lateinit var playbackLoading: TuningBar
    private lateinit var voiceInput: NativeVoiceInput
    private var voiceVolume = 1f
    private var voiceDucked = false
    private var focusEpoch = 0
    private var pendingFocusList: RecyclerView? = null
    private var pendingFocusEpoch = -1
    private var captionSawCue = false
    private var captionScanCount = 0
    private var captionProbeScheduled = false
    private val probeCaptions = Runnable {
        captionProbeScheduled = false
        if (::player.isInitialized && player.currentCues.cues.isNotEmpty()) { captionSawCue = true; return@Runnable }
        if (started && firstFrame && subtitleMode() == CaptionTracks.AUTO && !captionSawCue && captionScanCount < 6) {
            val choices = CaptionTracks.choices(player.currentTracks)
            val fallback = choices.filter { it.compatibility }
            if (fallback.size > 1 && fallback.size == choices.size) {
                val selected = fallback.indexOfFirst { it.group.isTrackSelected(it.index) }.coerceAtLeast(0)
                captionScanCount++; selectCaption(fallback[(selected + 1) % fallback.size])
            }
        }
    }
    private lateinit var playbackError: TextView
    private lateinit var dockHint: View
    private lateinit var categoryColumn: LinearLayout
    private lateinit var navigationRail: NavigationRail
    private lateinit var searchButton: Button
    private lateinit var settingsButton: Button
    private lateinit var updateBadge: TextView
    private lateinit var headerSurface: FrameLayout
    private lateinit var headerArtwork: ImageView
    private lateinit var programmeArtwork: ProgrammeArtwork
    private lateinit var headerInfo: LinearLayout
    private lateinit var guideSearch: GuideSearchBar
    private lateinit var playlistSearch: PlaylistSearch
    private lateinit var searchPanel: PlaylistSearchPanel
    private var searchedDemand = emptyList<OnDemand>()
    /** The media server's titles for the words searched; they lead Search, with the playlists' copies folded under them. */
    private var searchedServer = emptyList<OnDemand>()
    private var serverSearchBusy = false
    private var serverSearchFailed = false
    // Network timeouts must never queue local channel and programme lookups behind them.
    private val serverSearchWorker = workers.pool("server-search", background = true)
    private var serverSearchTask: java.util.concurrent.Future<*>? = null
    private var serverSearchEpoch = 0
    private var searchLoading = false
    private var searchedLive = emptyList<PlaylistLiveSearch.Match>()
    private var searchedMedia = emptyList<OnDemand>()
    private var liveSearchBusy = false
    private var liveSearchEpoch = 0
    private var liveSearchTask: java.util.concurrent.Future<*>? = null
    private val liveSearchWorker = workers.pool("live-search", background = true)
    private var searchWarning = ""
    private var vodRequest: VodStart.Request? = null
    private lateinit var vodStartPanel: VodStartPanel
    private var vodMode = "movie"
    private var vodReturnGuide = false
    private var vodEpisodeResolving = false
    private var vodSeriesChoice: OnDemand? = null
    private lateinit var details: PlaybackDetails
    private val vodAvailability = VodAvailability()
    private val updateVodDetails = object : Runnable {
        override fun run() { if (!closed && started && details.isVisible) refreshDetails() }
    }
    private lateinit var retryPanel: LinearLayout
    // Where the remote was when a playback error took it to Retry; it goes back there when Retry closes the error.
    private var retryReturnFocus: View? = null
    // The stream failed while the guide or Sports was in front. The page keeps the remote and the error waits for full screen,
    // as a cable box's guide never covers itself with the channel's error.
    private var failedBehindPage = false
    private var sources = emptyList<Source>()
    private var source: Source? = null
    private lateinit var playlists: PlaylistCatalog
    private var browsePlaylist: String? = null
    private val playlistVersions = mutableMapOf<String, Int>()
    private val playlistMetadata = mutableSetOf<String>()
    private val playlistLoading = mutableSetOf<String>()
    private val additionalLaunch = mutableSetOf<String>()
    private val playlistFilters = mutableMapOf<String, GuideFilters>()
    private val providerOrders = mutableMapOf<String, List<String>>()
    private data class GroupCache(val channels: List<Channel>, val order: List<String>, val usa: Boolean, val groups: List<String>)
    private val playlistGroups = mutableMapOf<String, GroupCache>()
    private fun groupsFor(selected: Source): List<String> {
        val channels = providerViews[selected.id]?.channels.orEmpty(); val order = providerOrders[selected.id].orEmpty(); val usa = store.usaFirst(selected)
        playlistGroups[selected.id]?.takeIf { it.channels === channels && it.order == order && it.usa == usa }?.let { return it.groups }
        val groups = CategoryOrder.provider(channels.filter { !it.media }.map { it.group }, order).let { if (usa) CategoryOrder.usaFirst(it) else it }
        playlistGroups[selected.id] = GroupCache(channels, order, usa, groups); return groups
    }
    private val providerViews = mutableMapOf<String, Guide>()
    private var catchupGuide: Guide? = null
    private var catchupAny = false
    /** Whether any channel offers catch-up, worked out once per lineup instead of on every filter. */
    private fun hasCatchup(): Boolean { if (catchupGuide !== guide) { catchupGuide = guide; catchupAny = guide.channels.any(Catchup::supported) }; return catchupAny }
    private fun playlistId(channel: Channel) = channel.playlistId.ifBlank { if (::playlists.isInitialized) playlists.legacySource else source?.id.orEmpty() }
    private fun owner(channel: Channel?): Source? = if (channel == null) source else sources.firstOrNull { it.id == playlistId(channel) }
    private fun owner(item: OnDemand): Source? = if (item.playlistId.isBlank()) source else sources.firstOrNull { it.id == item.playlistId } ?: jellyfinServers.firstOrNull { it.id == item.playlistId }
    private fun enabledSources() = sources.filter { it.enabled }
    private fun playbackSource() = onDemand?.let(::owner) ?: owner(current)
    private fun channelLabel(channel: Channel) = EventChannelNames.name(channel) + if (enabledSources().size > 1) " · ${owner(channel)?.name.orEmpty()}" else ""
    private fun allowed(channel: Channel) = owner(channel)?.let { it.enabled && Network.allowed(channel.url, it.allowHttp) } == true
    private val programmeIndexWorker = workers.pool("programme-index", background = true)
    private val programmeIndexBuilder = GuideProgrammeIndex.Builder()
    @Volatile private var programmeIndex: GuideProgrammeIndex? = null
    private var programmeIndexTask: java.util.concurrent.Future<*>? = null
    private var programmeIndexStartedAt: Long? = null
    private val prepareProgrammeIndex = Runnable { buildProgrammeIndex() }

    /**
     * Sports does not build the guide index as it opens (that made opening it stutter). Once its cards are up and live games
     * are waiting to look for streams, it asks for one: without it each card reads the whole lineup.
     */
    private var sportsIndexWanted = false
    /**
     * The background Sports pass also wants the index while live games still need their first look: without it each
     * game's search read the whole guide, about five seconds a game on an onn 4K Pro.
     */
    private var sportsBackgroundIndexWanted = false
    private fun programmeIndexAllowed() = started && !closed && (guideVisible && (!sportsVisible || sportsIndexWanted) || sportsBackgroundIndexWanted && !(sportsVisible && guideVisible))
    private fun wantSportsIndex() {
        if (sportsIndexWanted) return
        sportsIndexWanted = true; scheduleProgrammeIndex()
    }
    private fun scheduleProgrammeIndex() {
        handler.removeCallbacks(prepareProgrammeIndex)
        if (!programmeIndexAllowed() || guide.programmes.isEmpty() || programmeIndex?.isFor(guide) == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        // A short EPG batch can arrive every fraction of a second. Do not rebuild the lineup for each one.
        val next = programmeIndexStartedAt?.let { it + 30000 - now } ?: 0L
        handler.postDelayed(prepareProgrammeIndex, maxOf(1800L, next))
    }

    private fun buildProgrammeIndex() {
        if (!programmeIndexAllowed() || programmeIndex?.isFor(guide) == true) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastInputAt < 1200 || programmeIndexTask?.isDone == false || sportsVisible && (liveSportsChecking || sportsExtrasDelay() > 0)) {
            scheduleProgrammeIndex()
            return
        }
        val snapshot = guide
        programmeIndexStartedAt = now
        programmeIndexTask = programmeIndexWorker.submit {
            val ready = programmeIndexBuilder.prepare(snapshot, System.currentTimeMillis())
            if (Thread.currentThread().isInterrupted) return@submit
            handler.post {
                if (programmeIndexAllowed() && ready.isFor(guide)) {
                    programmeIndex = ready
                    if (::searchPanel.isInitialized && searchPanel.isVisible && query.isNotBlank()) searchLivePlaylist()
                    if (sportsVisible && !sportsPanel.watching) queueSportsPrefetch()
                }
            }
        }
    }

    private fun pauseProgrammeIndex() {
        handler.removeCallbacks(prepareProgrammeIndex)
        if (programmeIndexTask?.cancel(true) == true) programmeIndexStartedAt = null
        programmeIndexTask = null
    }
    private var guide = Guide.EMPTY
        set(value) {
            val changed = field.channels !== value.channels || field.programmes !== value.programmes
            field = value
            if (changed) scheduleProgrammeIndex()
        }
    private var channelIndex = GuideChannelIndex()
    private data class SidebarPlaylistShape(val id: String, val name: String, val groups: List<String>, val visible: Set<String>, val collapsed: Boolean, val loading: Boolean)
    private var sidebarShape: Any? = null
    private var current: Channel? = null
    private var focused: Channel? = null
    private var favorites = emptySet<String>()
    private var favoritesOnly = false
    private var localOnly = false
    private var localIds = emptySet<String>()
    private var localLineup: List<Channel>? = null
    private var localQuery = ""
    private var localLoading = false
    private var localSourceId = ""
    private lateinit var localProgress: ProgressBar
    private val localWorker = workers.pool("local", background = true)
    private var localTask: java.util.concurrent.Future<*>? = null
    private val localStations by lazy { LocalChannels(assets.open("local-stations.tsv").bufferedReader().use { it.readText() }) }
    private lateinit var guideTabs: LinearLayout
    private lateinit var allChannelsTab: Button
    private lateinit var localTab: Button
    private lateinit var catchupTab: Button
    private var filters = GuideFilters()
    private var sportsFilters = GuideFilters()
    private var sportsQualityChanged = false
    private var videoInfo = mutableMapOf<String, VideoInfo>()
    private var videoSavePending = false
    private val saveVideoReadings = Runnable {
        videoSavePending = false
        val saved = videoInfo.toMap(); val owners = sources.toList()
        if (::playlists.isInitialized) cacheWrites.execute { owners.forEach { selected -> store.saveVideoInfo(selected, saved.filterKeys { playlists.belongs(selected, it) }.mapKeys { playlists.rawKey(selected.id, it.key) }) } }
    }
    private fun flushVideoReadings() {
        if (videoSavePending) { handler.removeCallbacks(saveVideoReadings); saveVideoReadings.run() }
    }
    private var providerGroups = emptyList<String>()
    private var playbackUrl = ""
    @Volatile private var firstFrame = false
    private var expectedMediaId = ""
    private var alternateUsed = false
    @Volatile private var lastVideoInfo: VideoInfo? = null
    @Volatile private var playbackToken = 0
    private lateinit var providerFactory: DataSource.Factory
    private lateinit var mediaFactory: DefaultMediaSourceFactory
    private val streamer = StreamerQuirks.active
    /** Counts the playing stream's bytes, live or on demand, for the performance report (see [Traffic]). */
    private val streamTraffic = object : androidx.media3.datasource.TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferStart(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork) Traffic.stream(Traffic.now(), bytesTransferred.toLong())
        }
        override fun onTransferEnd(source: DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
    }
    private val tsFlags = StreamerQuirks.tsFlags(streamer)
    private var group: String? = null
    private var query = ""
    @Volatile private var generation = 0
    private var guideVisible = true
    private var started = false
    private var closed = false
    private var hasPlayedChannel = false
    private val streamHealth = StreamHealth()
    private val playbackJournal = PlaybackJournal()
    private var performanceOverlay: PerformanceOverlay? = null
    private fun syncPerformanceOverlay() {
        if (!started || !store.performanceOverlay) {
            performanceOverlay?.close()
            performanceOverlay = null
        } else if (performanceOverlay == null) {
            performanceOverlay = PerformanceOverlay(this, player, video.videoSurfaceView!!, {
                PerformanceOverlay.VideoReading(expectedMediaId, frameRates.requestedRate, lastVideoInfo, firstFrame, playbackDroppedFrames)
            }, playbackJournal)
        }
    }
    private var journalSampleAt = 0L
    private fun journal(event: PlaybackJournal.Event, dropped: Int = 0, code: Int? = null) {
        val runtime = Runtime.getRuntime()
        playbackJournal.record(event, android.os.SystemClock.elapsedRealtime(), player.totalBufferedDuration,
            runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory(), if (multiview.active) multiview.streamCount else 1, dropped,
            code, player.currentLiveOffset.takeIf { onDemand == null && it >= 0 }, player.isLoading)
    }
    private var playbackRebuffers = 0
    private var playbackReconnects = 0
    private var playbackLoadErrors = 0
    private var playbackDroppedFrames = 0L
    private var playbackPhase = PlaybackPhase.OPENING
    private var startupFailures = StartupFailures()
    private var reconnects = ReconnectBudget()
    private val playbackProgress = PlaybackProgress()
    private val sportsRecovery = SportsBufferRecovery()
    @Volatile private var progressFrameToken = -1
    @Volatile private var progressFrameUs = Long.MIN_VALUE
    private var monitoringPlayback = false
    private val debugVideoOutput = if (BuildConfig.DEBUG) VideoOutputTrace() else null

    private fun sampleDebugVideoOutput(now: Long, position: Long, ready: Boolean) {
        val trace = debugVideoOutput ?: return
        val counters = player.videoDecoderCounters
        if (!ready || onDemand != null || multiview.active || settingsPanel?.opened == true || searchPanel.isVisible || counters == null) {
            trace.pause()
            return
        }
        val screen = when {
            library.opened -> VideoOutputTrace.Screen.LIBRARY
            sportsVisible && guideVisible -> VideoOutputTrace.Screen.SPORTS
            guideVisible -> VideoOutputTrace.Screen.GUIDE
            else -> VideoOutputTrace.Screen.FULLSCREEN
        }
        counters.ensureUpdated()
        trace.sample(playbackToken, screen, now, position, counters.renderedOutputBufferCount)
    }

    private val monitorPlayback = object : Runnable {
        override fun run() {
            monitoringPlayback = false
            if (!ownsPlayback()) { playbackProgress.reset(); debugVideoOutput?.pause(); return }
            val state = player.playbackState
            val active = firstFrame && player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                player.playerError == null && !retryPanel.isVisible && !failedBehindPage && (state == Player.STATE_READY || state == Player.STATE_BUFFERING)
            val monotonic = android.os.SystemClock.elapsedRealtime()
            if (onDemand == null && !multiview.active) current?.let { streamHealth.observe(it.id, monotonic, active && state == Player.STATE_READY) }
            if (monotonic - journalSampleAt >= 5000) { journalSampleAt = monotonic; journal(PlaybackJournal.Event.SAMPLE) }
            observeTunneledRate()
            // Tunneled frames never reach the app, so only the playback position can show progress.
            val tunnel = tunneled()
            val frame = if (!tunnel && !multiview.active && player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) progressFrameUs.takeIf { progressFrameToken == playbackToken } ?: Long.MIN_VALUE else null
            if (recoverBufferedSports(monotonic, state == Player.STATE_BUFFERING)) return
            val buffer = player.totalBufferedDuration
            val position = player.currentPosition
            if (active && state == Player.STATE_BUFFERING && firstFrame) {
                val insight = Traffic.explain(buffer)
                if (insight != PlaybackInsight.WAITING && insight != lastVersionIssue) playbackTrouble(insight)
            }
            sampleDebugVideoOutput(monotonic, position, active && state == Player.STATE_READY)
            val stalled = playbackProgress.stalled(playbackToken, monotonic, position, frame, state == Player.STATE_BUFFERING, active, bufferedMs = buffer)
            if (tunnel && !multiview.active) playbackProgress.takeReadyPositionPause(monotonic)?.let { duration ->
                val screen = when {
                    library.opened -> " in Library"
                    sportsVisible && guideVisible -> " in Sports"
                    else -> ""
                }
                Diagnostics.hiccup("Tunneled playback position stopped for ${duration} ms$screen", buffer)
            }
            if (stalled) {
                playbackTrouble(Traffic.explain(buffer, if (Traffic.now() - lastDropAt < 10_000) 5 else 0), failed = true)
                reconnectOrFail(if (onDemand != null) "Playback stopped advancing. Retry resumes this title from your saved position. (STREAM_STALLED)" else "Playback stopped advancing. Choose Retry to reconnect this channel. (STREAM_STALLED)")
                return
            }
            if (state == Player.STATE_READY || state == Player.STATE_BUFFERING) { monitoringPlayback = true; handler.postDelayed(this, 1000) }
        }
    }
    private var unavailable = UnavailableChannels()
    private var lastWorkingChannel: Channel? = null
    private var groupsForChannels: List<Channel>? = null
    private var groupsForOrder: List<String>? = null
    private var voiceSearchPending = false
    private val filterSearch = Runnable {
        query = guideSearch.query()
        if (searchPanel.isVisible) updatePlaylistSearch() else applyFilter()
    }
    private val hideDetails = object : Runnable {
        override fun run() { if (details.isVisible && details.checkingVod) handler.postDelayed(this, 1000) else closeDetails() }
    }
    private val workingUrls = mutableMapOf<String, String>()
    private val retry = Runnable { if (started && (current != null || onDemand != null)) playAttempt(PlaybackPhase.RECONNECTING) }
    // Give a resolver one fresh request if no stream bytes arrive. A slow but active transfer keeps its full window.
    private val serverFirstBytesTimeout = Runnable {
        if (ownsPlayback() && openingServer() && !serverRetried && !Traffic.hasStreamData) {
            journal(PlaybackJournal.Event.NO_STREAM_DATA)
            playbackTrouble(PlaybackInsight.NO_DATA, failed = true)
            serverCopyFailed(null)
        }
    }
    private val revealBuffering = Runnable { if (started && (current != null || onDemand != null) && player.playbackState == Player.STATE_BUFFERING) showPlaybackLoading(PlaybackPhase.BUFFERING) }
    private val startupTimeout = Runnable {
        if (started && (current != null || onDemand != null) && !firstFrame) {
            if ((!openingServer() || Traffic.hasStreamData) && tunnelingFailed()) return@Runnable
            performanceOverlay?.sports?.playing?.outcome("startup timeout")
            playbackTrouble(if (Traffic.hasStreamData) "Data arrived but the video took too long to start." else PlaybackInsight.NO_DATA, failed = true)
            if (openingServer()) {
                journal(PlaybackJournal.Event.STARTUP_TIMEOUT)
                serverCopyFailed(null)
                return@Runnable
            }
            if (onDemand != null) { reconnectOrFail("This title did not resume. Retry continues from your saved position. (STREAM_TIMEOUT)"); return@Runnable }
            if (!hasPlayedChannel && !resumeCanFallBack() && tryAlternate()) return@Runnable
            if (onDemand == null && hasPlayedChannel) { reconnectOrFail("The channel did not resume. Choose Retry to reconnect. (STREAM_TIMEOUT)"); return@Runnable }
            showPlaybackFailure("No video arrived within 15 seconds. Try another channel or choose a stream format in Settings. (STREAM_TIMEOUT)")
        }
    }
    private var backLongPressed = false
    /** Set when holding Left opened the programme list: the rest of that press (repeats, release) does nothing else. */
    private var leftHeld = false
    private val leftHold = Runnable {
        if (!guideVisible && onDemand == null && !details.isVisible && retryPanel.visibility != View.VISIBLE) current?.let { leftHeld = true; openBrowser(true, it, history = true) }
    }
    private val backHold = Runnable { if (guideVisible && settingsPanel?.opened != true && current != null) { backLongPressed = true; showGuide(false) } }
    private val hideNowPlaying = Runnable { nowPlaying.hide() }
    private val minuteTick = object : Runnable {
        override fun run() { if (!closed) { if (unavailable.prune(System.currentTimeMillis())) { saveUnavailable(); applyFilter() }; if (guideVisible) { updateTimes(); adapter.refreshRows(); if (sportsVisible) scheduleSports() else (focused ?: current)?.let(::showInfo) }; if (details.isVisible) refreshDetails(); handler.postDelayed(this, 60000) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        LastExit.install(applicationContext)
        NavigationSound.prepare(applicationContext)
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
        store = SecureStore(this)
        runCatching { store.addNewSportsLeagues() }
        Motion.use(store.navigationAnimation, store.navigationSpeed)
        reminders = runCatching { store.read("game-reminders.enc")?.let { GameReminders.from(org.json.JSONObject(it.toString(Charsets.UTF_8))) } }.getOrNull() ?: GameReminders()
        // The optional metadata service was removed in 0.50.8; drop its saved address and poster cache.
        imports.execute { runCatching { store.delete("metadata-addon.enc"); store.delete("metadata-posters.enc") } }
        // The provider's event channel names from the last run, so Sports can match event channels before it answers again.
        cacheWrites.execute { savedEventNames = runCatching { store.read(EVENT_NAMES_FILE)?.let { saved ->
            EventChannelNames.Saved.from(saved.toString(Charsets.UTF_8), store.sources().mapTo(hashSetOf()) { it.id }, System.currentTimeMillis()) } }.getOrNull() }
        logos = LogoLoader(160, 12 * 1024 * 1024, GuideLogoFiles(this))
        configureAppearance(); GuideClock.use24Hour = store.clock24; sportsTeam = "live"
        // Build the team-name index off the screen thread; its first use there froze the screen for about half a second.
        imports.execute { runCatching { SportsGuide.teams(Programme("warm", "NFL: Buffalo Bills at New York Jets", 0, 1)) } }
        buildUi()
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(WindowInsets.Type.systemBars())
        else window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        providerFactory = DataSource.Factory { if (onDemand == null) LiveProviderDataSource { playbackSource()?.allowHttp == true }.apply { addTransferListener(streamTraffic) } else ProviderDataSource({ playbackSource()?.allowHttp == true }, { onDemand?.let { Jellyfin.native(it.id) != null } == true }).apply { addTransferListener(streamTraffic) } }
        mediaFactory = DefaultMediaSourceFactory(providerFactory, DefaultExtractorsFactory().setTsExtractorFlags(tsFlags).setTsSubtitleFormats(CaptionTracks.compatibility)).setLoadErrorHandlingPolicy(ProviderLoadErrors(demand = { onDemand != null }, demandPlaying = { onDemand != null && firstFrame }))
        val loadControl = PlaybackLoadControl()
        sourceVideoFrames = SourceVideoFrames(androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory.getDefault(this)) { playbackToken }
        AudioOutput.decodeOnBox = store.decodeAudioOnBox
        val renderers = object : DefaultRenderersFactory(this) {
            override fun getCodecAdapterFactory() = sourceVideoFrames
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean) =
                super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)?.let(AudioOutput::sink)
        }.setEnableDecoderFallback(true)
            // Spare's own DTS and Dolby TrueHD decoder runs after the box's decoders, which AudioOutput.codecs keeps away from those formats.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON).setMediaCodecSelector(AudioOutput.codecs)
        player = ExoPlayer.Builder(this, renderers).setMediaSourceFactory(mediaFactory).setLoadControl(loadControl)
            .setAudioAttributes(androidx.media3.common.AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF).build()
        video.player = player
        multiview = Multiview(root, video, player, ::button, providerFactory, store, { channel -> tune(channel); showGuide(false) }, { showGuide(true) }, sourceFor = { owner(it) }, currentChannel = { current }).also { views ->
            views.fullScreenMain = { showGuide(false) }
            views.addGame = { closeDetails(); switchMode(true) }
            views.addChannel = { closeDetails(); switchMode(false) }
        }
        applySubtitleAppearance()
        frameRates = FrameRates(this, video.videoSurfaceView as SurfaceView, streamer).apply { enabled = store.frameRateMatching }
        voiceInput = NativeVoiceInput(this, { guideSearch.message(it) }, { words ->
            if (guideSearch.isVisible && started) { guideSearch.setQuery(words); finishSearch(false) }
        }, { listening ->
            if (listening && !voiceDucked) { voiceVolume = player.volume; voiceDucked = true; player.volume = 0f }
            else if (!listening && voiceDucked) { voiceDucked = false; player.volume = voiceVolume }
        })
        applyCaptionPreference()
        var qualityFormat: androidx.media3.common.Format? = null
        var qualityCodec: android.media.MediaFormat? = null
        var qualityHeader = AvcHeader.Info()
        var qualityCodecRate = 0f
        var qualityToken = -1
        var qualityPostedAt = 0L
        player.setVideoFrameMetadataListener { pts, _, format, codec ->
            val token = playbackToken
            progressFrameUs = pts; progressFrameToken = token
            val measured = cadence.observe(token, pts)
            measuredFrameRate = measured
            val now = android.os.SystemClock.elapsedRealtime()
            // Keep frame progress/cadence exact; defer format parsing, exceptions,
            // display requests and UI snapshots off the per-frame hot path.
            if (qualityToken == token && now - qualityPostedAt < 500) return@setVideoFrameMetadataListener
            if (qualityToken != token || qualityFormat !== format || qualityCodec !== codec) {
                qualityToken = token; qualityFormat = format; qualityCodec = codec
                qualityCodecRate = runCatching { codec?.getFloat(android.media.MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                    ?: runCatching { codec?.getInteger(android.media.MediaFormat.KEY_FRAME_RATE)?.toFloat() }.getOrNull() ?: 0f
                val buffers = format.initializationData.toMutableList()
                listOf("csd-0", "csd-1").forEach { key -> runCatching {
                    codec?.getByteBuffer(key)?.duplicate()?.let { data -> if (data.remaining() in 4..65536) buffers.add(ByteArray(data.remaining()).also(data::get)) }
                } }
                qualityHeader = if (format.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_H264) AvcHeader.read(buffers) else AvcHeader.Info()
                scanEvidence = if (qualityHeader.known) (if (qualityHeader.interlaced) "SPS interlaced" else "SPS progressive") else if (VideoRate.interlaced(format)) "MPEG-2 interlaced" else "unknown"
            }
            decoderFrameRate = qualityCodecRate
            val info = VideoRate.observation(format, measured, qualityCodecRate, qualityHeader, sourceVideoFrames.rate(token))
            if (!multiview.active) frameRates.observe(info.fps, info.evidence in setOf("input timestamps", "SPS timing"))
            if (now - qualityPostedAt >= 500) {
                qualityPostedAt = now
                // Player callbacks and persisted UI state have different threads.
                // Check first-frame/media ownership only after entering the UI thread.
                handler.post {
                    if (firstFrame && token == playbackToken) {
                        val size = player.videoSize
                        val width = info.width.takeIf { it > 0 } ?: size.width
                        val height = info.height.takeIf { it > 0 } ?: size.height
                        if (width > 0 && height > 0) recordVideo(info.copy(width = width, height = height))
                    }
                }
            }
        }
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(confirmPlayback)
                stableVersionUrl = onDemand?.url?.takeIf { isPlaying }
                if (stableVersionUrl != null) handler.postDelayed(confirmPlayback, 20_000L)
                if (onDemand == null && !multiview.active) current?.let { streamHealth.observe(it.id, android.os.SystemClock.elapsedRealtime(), isPlaying && firstFrame) }
                syncPlaybackMonitoring()
                if (onDemand != null) { refreshDemandControls(); handler.removeCallbacks(hideDemandControls); if (isPlaying && demandControls.isShown) handler.postDelayed(hideDemandControls, 8000) }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { syncPlaybackMonitoring() }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (started && player.currentMediaItem?.mediaId == expectedMediaId) journal(PlaybackJournal.Event.DISCONTINUITY, code = reason)
            }
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) { syncPlaybackMonitoring() }
            override fun onTracksChanged(tracks: Tracks) { applySubtitleAppearance(); reconcileCaptions(); noteUnplayableAudio(tracks) }
            override fun onCues(cueGroup: CueGroup) {
                SubtitleAppearance.render(video, cueGroup.cues, store.subtitleSize)
                if (cueGroup.cues.isNotEmpty()) { captionSawCue = true; cancelCaptionProbe() }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (!started || (current == null && onDemand == null) || player.playerError !== error) return
                if (guideVisible && !sportsVisible) updateGuideHint()
                cancelPlaybackCallbacks()
                // A decoder or audio output that cannot run tunneled fails here: play the stream normally from now on.
                if (error.errorCode in setOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED,
                        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED) && tunnelingFailed()) return
                val http = PlaybackErrors.httpFailure(error)
                val statusCode = http?.responseCode
                val reason = PlaybackInsight.failure(error.errorCode, statusCode, PlaybackErrors.rangeIgnored(error),
                    generateSequence<Throwable>(error) { it.cause }.take(12).any { it is java.net.SocketTimeoutException })
                playbackTrouble(reason ?: "Playback stopped before the video finished.", failed = true)
                performanceOverlay?.sports?.playing?.playerError(statusCode, error.errorCode)
                if (onDemand == null && hasPlayedChannel && error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    if (!reconnects.take(android.os.SystemClock.elapsedRealtime())) { showPlaybackFailure(PlaybackErrors.message(error)); return }
                    playbackReconnects++; journal(PlaybackJournal.Event.LIVE_WINDOW_RECOVERY)
                    showPlaybackLoading(PlaybackPhase.RECONNECTING); player.seekToDefaultPosition(); player.prepare(); syncPlaybackMonitoring(); return
                }
                if (StartupFailures.endpointMissing(statusCode, http?.dataSpec?.uri?.toString(), playbackUrl)) {
                    onDemand?.takeIf { it.kind in setOf("movie", "episode") }?.let { item -> owner(item)?.let { library.repository.markMissing(it, item) } }
                }
                if (!hasPlayedChannel && onDemand == null) {
                    startupFailures.record(statusCode, http?.dataSpec?.uri?.toString(), playbackUrl)
                    if (statusCode !in setOf(401, 403, 429) && !resumeCanFallBack() && tryAlternate()) return
                    if (startupFailures.allEndpointsMissing()) { hideUnavailable(); return }
                }
                if (statusCode in setOf(401, 403, 429)) sportsPlaybackPlan?.accepted = true
                if (!hasPlayedChannel && onDemand == null && fallBackFromResume()) return
                if (!hasPlayedChannel && onDemand == null && sportsPlaybackPlan != null) { showPlaybackFailure(PlaybackErrors.message(error)); return }
                if (onDemand != null && serverCopyFailed(statusCode)) return
                if (onDemand?.let { it.kind in setOf("movie", "episode") && Jellyfin.native(it.id) == null } == true && PlaybackErrors.rangeIgnored(error)) {
                    showPlaybackFailure("The provider didn’t send the requested part of this video. Retry or choose another copy in Versions.", providerRange = true)
                    return
                }
                if (StartupFailures.retryMissingLive(statusCode, hasPlayedChannel, onDemand == null)) reconnectOrFail(PlaybackErrors.message(error))
                else if (statusCode != null && statusCode in 400..499 && statusCode !in setOf(408, 429)) showPlaybackFailure(PlaybackErrors.message(error))
                else if (statusCode == 429) showPlaybackFailure(PlaybackErrors.message(error))
                else reconnectOrFail(PlaybackErrors.message(error))
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state != player.playbackState) return
                if (state == Player.STATE_BUFFERING && firstFrame && hasPlayedChannel && player.playWhenReady) {
                    playbackRebuffers++; journal(PlaybackJournal.Event.BUFFERING)
                    val cause = Traffic.explain(player.totalBufferedDuration)
                    playbackTrouble(cause, failed = playbackRebuffers >= 2)
                    Diagnostics.hiccup("Stream stalled", player.totalBufferedDuration)
                    if (onDemand == null && !multiview.active && presentationStalls.stalled(player.totalBufferedDuration, android.os.SystemClock.elapsedRealtime())) presentationStalled()
                    if (onDemand == null && !multiview.active) current?.let { streamHealth.problem(it.id, android.os.SystemClock.elapsedRealtime()) }
                }
                // Rebuffering only defers new Sports searches (prefetchSportsStream waits for READY).
                // Cancelling the one in flight restarted it on every stall, so slow devices never
                // finished matching a game.
                if (state == Player.STATE_BUFFERING) { playbackWarmup.reset(); idleBrowse.pause() }
                if (state == Player.STATE_READY && sportsVisible && guideVisible && !sportsPanel.watching) queueSportsPrefetch()
                if (state == Player.STATE_READY && onDemand != null && player.duration > 0) Traffic.titleDurationMs = player.duration
                syncPlaybackMonitoring(); syncReplayDiscovery()
                if (state == Player.STATE_ENDED && started && onDemand != null && startOver != null) continueStartOver()
                else if (state == Player.STATE_ENDED && started && onDemand != null) { saveDemandProgress(ended = true); showDemandControls() }
                else if (state == Player.STATE_ENDED && started && current != null) reconnectOrFail("The provider ended this stream. Try another channel or Retry. (STREAM_ENDED)")
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { videoDecoderName = decoderName }
            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) { audioDecoderName = decoderName }
            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig) { audioRoute = AudioOutput.route(audioTrackConfig, audioDecoderName); handler.post(::noteSound) }
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (started && player.currentMediaItem?.mediaId == expectedMediaId) {
                    playbackDroppedFrames += droppedFrames.coerceAtLeast(0)
                    if (droppedFrames >= 5) {
                        lastDropAt = Traffic.now()
                        if (player.totalBufferedDuration >= 3000) playbackTrouble(PlaybackInsight.RENDER)
                        Diagnostics.hiccup("Dropped $droppedFrames video buffers ($elapsedMs ms since last drop report)", player.totalBufferedDuration)
                    }
                    journal(PlaybackJournal.Event.DROPPED_FRAMES, droppedFrames)
                }
            }
            override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, error: java.io.IOException, wasCanceled: Boolean) {
                if ((!wasCanceled || openingServer()) && !eventTime.timeline.isEmpty && eventTime.timeline.getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem.mediaId == expectedMediaId) {
                    val event = when {
                        error is java.net.SocketTimeoutException -> PlaybackJournal.Event.SOCKET_TIMEOUT
                        PlaybackErrors.rangeIgnored(error) -> PlaybackJournal.Event.RANGE_IGNORED
                        else -> PlaybackJournal.Event.LOAD_ERROR
                    }
                    playbackLoadErrors++
                    journal(event, code = PlaybackErrors.httpFailure(error)?.responseCode)
                }
            }
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (eventTime.timeline.isEmpty || eventTime.timeline.getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem.mediaId != expectedMediaId) return
                performanceOverlay?.sports?.playing?.firstFrame(expectedMediaId)
                firstFrame = true; hasPlayedChannel = true; startupResumeId = null; backgroundPlaybackReady(); journal(PlaybackJournal.Event.FIRST_FRAME)
                if (guideVisible && !sportsVisible) updateGuideHint()
                sportsPlaybackPlan?.takeIf { it.channel?.id == current?.id }?.let { plan ->
                    // A working stream is accepted immediately; quality never triggers another connection.
                    plan.accepted = true
                }
                if (pendingSportsTune == current?.id && pendingSportsTune != null) { pendingSportsTune = null; sportsPanel.finishTuning(); if (sportsVisible && guideVisible && sportsPlaybackPlan?.backgroundRecovery != true) showGuide(false) }
                if (onDemand == null) {
                    lastWorkingChannel = current
                    current?.let { live -> owner(live)?.let { selected ->
                        cacheWrites.execute { runCatching { LastViewing.live(selected, live).save(store) } }
                    } }
                } else if (onDemand?.kind in setOf("movie", "episode")) rememberTitle() else clearLastViewing()
                if (onDemand == null) current?.let { channel -> owner(channel)?.let { store.setLast(it, channel) }; store.recentFeeds = listOf(channel.id) + store.recentFeeds; workingUrls[channel.id] = playbackUrl; if (unavailable.restore(channel.id)) { saveUnavailable(); applyFilter() } }
                cancelPlaybackCallbacks(); reconcileCaptions(); hideRetryPanel(); playbackLoading.visibility = View.GONE
                syncPlaybackMonitoring()
                player.videoFormat?.let { format ->
                    if (format.width > 0 && format.height > 0) recordVideo(VideoInfo(format.width, format.height, VideoRate.resolve(format.frameRate, 0f, interlaced = VideoRate.interlaced(format)), VideoRate.interlaced(format)))
                }
            }
        })
        updater = Updater(this, store) { release -> availableUpdate = release?.version; updateBadge.visibility = if (release == null) View.GONE else View.VISIBLE; settingsButton.contentDescription = if (release == null) "Settings" else "Settings · update available" }
        sources = runCatching { store.sources() }.getOrElse {
            notice("Source storage unavailable", "Android could not unlock saved credentials. Add your source again; no credentials have been sent elsewhere.")
            emptyList()
        }
        jellyfinServers = runCatching { store.jellyfinServers() }.getOrDefault(emptyList()); Jellyfin.deviceId = store.jellyfinDevice
        val selected = sources.firstOrNull { it.enabled && it.id == store.active } ?: sources.firstOrNull { it.enabled }
        if (selected == null) { status.text = if (sources.isEmpty()) "Add a playlist in Settings to start watching" else "Enable a playlist in Settings to start watching"; if (sources.isEmpty()) handler.post { if (store.onboarded) editSource(null) else openOnboarding() } }
        else { load(selected); readLastViewing(selected) }
        scheduleWhatsNew(existingUser = store.onboarded || sources.isNotEmpty(), show = selected != null)
        PlaylistRefresh.listen(this) { selectedSource, result ->
            if (!closed && selectedSource.enabled && sources.any { it == selectedSource } && selectedSource !in ownRefreshes) {
                if (started) result.guide?.let { receivePlaylist(selectedSource, it) } else if (source == selectedSource) deferredRefresh = result
            }
        }
        RefreshJobs.configure(this, sources); handler.post(refreshTick)
        handler.post(minuteTick)
        updater.check(startup = true)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float = 16f) = TextView(this).apply { text = value; textSize = size; typeface = AppFont.face(); setTextColor(Color.WHITE) }
    private fun button(value: String, click: () -> Unit) = Button(this).apply {
        isFocusableInTouchMode = true; text = value; textSize = 12f; isAllCaps = false; setPadding(dp(14), 0, dp(14), 0)
        minWidth = 0; minimumWidth = 0; minHeight = dp(34); minimumHeight = dp(34); typeface = AppFont.face(true)
        setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(GuideTheme.focusText, Color.WHITE)))
        fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(4).toFloat() }
        background = FocusFade().apply { addState(intArrayOf(android.R.attr.state_focused), shape(Color.WHITE)); addState(intArrayOf(), shape(Color.rgb(30, 30, 30))) }
        background = GuideTheme.background(resources.displayMetrics.density, Color.rgb(30, 30, 30), marker = true)
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(8) }
        setOnClickListener { click() }
    }
    private fun buildUi() {
        root = FrameLayout(this); setContentView(root) // The window itself is black; a second black layer here was painted for nothing.
        var lastSportsFocus: java.lang.ref.WeakReference<View>? = null
        root.viewTreeObserver.addOnGlobalLayoutListener { syncFailure() }
        root.viewTreeObserver.addOnGlobalFocusChangeListener { _, next ->
            if (next != null && ::remoteHint.isInitialized && guideVisible) {
                if (fastScrollOwner?.hasFocus() == false) clearFastScroll()
                // The two lists also update the hint after resolving their new row.
                if (!list.hasFocus() && !sidebar.hasFocus()) updateGuideHint()
            }
            val waiting = pendingFocusList
            if (waiting != null && next != null && generateSequence(next) { it.parent as? View }.none { it === waiting }) {
                ++focusEpoch; pendingFocusList = null
            }
            if (::navigationRail.isInitialized && navigationRail.isVisible && next != null) {
                val inSports = ::sportsPanel.isInitialized && generateSequence(next) { it.parent as? View }.any { it === sportsPanel }
                val inRail = generateSequence(next) { it.parent as? View }.any { it === navigationRail }
                if (inSports) lastSportsFocus = java.lang.ref.WeakReference(next)
                if (inRail && guideVisible && sportsVisible && !navigationRail.deliberateFocus) {
                    // Android can restore a dock button directly when Sports replaces or
                    // disables a focused view. Keep the dock closed and restore content.
                    navigationRail.contentHasFocus = true
                    navigationRail.focusChanged(false)
                    root.post {
                        if (started && guideVisible && sportsVisible && !navigationRail.deliberateFocus && navigationRail.hasFocus()) {
                            val previous = lastSportsFocus?.get()
                            if (previous?.isShown != true || !previous.isEnabled || !previous.requestFocus()) sportsPanel.focusGames()
                        }
                    }
                    return@addOnGlobalFocusChangeListener
                }
                navigationRail.contentHasFocus = inSports
                navigationRail.focusChanged(inRail)
            }
        }
        video = PlayerView(this).apply {
            useController = false; isFocusable = false; resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setKeepContentOnPlayerReset(true); setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER); contentDescription = "Current channel video"
        }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        guidePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(DOCK_INSET_DP), dp(18), dp(18), dp(14))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xF20B1018.toInt(), 0xC90B1018.toInt()))
        }
        root.addView(guidePanel, FrameLayout.LayoutParams(-1, -1))
        root.removeView(video); root.addView(video, FrameLayout.LayoutParams(-1, -1))
        guideSearch = GuideSearchBar(this, ::button, {
            // A hardware keyboard and recent-search chips can change the field without opening the IME.
            if (::voiceInput.isInitialized) voiceInput.stop()
            handler.removeCallbacks(filterSearch); handler.postDelayed(filterSearch, 150)
        }, ::voiceSearch, { voiceInput.stop(); voiceSearchPending = false }, { finishSearch(false) }, { finishSearch(true) })
        guideSearch.retryServer = {
            if (searchPanel.isVisible && serverSearchFailed && guideSearch.query() == query) {
                searchServer()
                renderPlaylistSearch()
            }
        }
        guidePanel.addView(guideSearch, LinearLayout.LayoutParams(-1, -2))
        guideTabs = LinearLayout(this).apply { tag = "guide-tabs" }
        allChannelsTab = button("All channels") { browsePlaylist = null; localOnly = false; group = null; favoritesOnly = false; applyFilter(); focusChannelAt(0) }.apply { tag = "guide-all" }
        localTab = button("Local") {
            if (store.localLocation.isBlank()) { playbackMenu(); settingsPanel?.selectSetting("Local channels") }
            else { browsePlaylist = null; localOnly = true; group = null; favoritesOnly = false; applyFilter(); if (localLoading && adapter.itemCount == 0) localTab.requestFocus() else focusChannelAt(0) }
        }.apply { tag = "guide-local" }
        catchupTab = button("Catch-up") { openCatchup() }.apply { tag = "guide-catchup"; contentDescription = "Browse past programmes on catch-up channels"; visibility = View.GONE }
        guideTabs.addView(allChannelsTab); guideTabs.addView(localTab); guideTabs.addView(catchupTab)
        localProgress = ProgressBar(this).apply { tag = "local-matching-progress"; isIndeterminate = true; visibility = View.GONE; contentDescription = "Finding local channels" }
        guideTabs.addView(localProgress, LinearLayout.LayoutParams(dp(20), dp(20)).apply { gravity = Gravity.CENTER_VERTICAL; marginStart = dp(8) })
        listOf(allChannelsTab, localTab, catchupTab).forEach { tab -> tab.setOnKeyListener { _, key, event -> when (key) {
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusChannel(); true }
            KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) openNavigation(); true }
            else -> false
        } } }
        guidePanel.addView(guideTabs, LinearLayout.LayoutParams(-1, dp(38)))
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        guidePanel.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        navigationRail = NavigationRail(this, ::search, { openSection(false) }, { openSection(true) }, { openLibrary() }, ::playbackMenu,
            ::enterNavigationContent, { ++focusEpoch; pendingFocusList = null })
        searchButton = navigationRail.search; settingsButton = navigationRail.settings; guideMode = navigationRail.guide
        sportsMode = navigationRail.sports; libraryButton = navigationRail.library; updateBadge = navigationRail.badge
        val navigation = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(12), 0); tag = "category-column" }; categoryColumn = navigation
        categoryHeading = text("CATEGORIES", 9f).apply { setTextColor(0xFFBAC6D4.toInt()); letterSpacing = .12f; setPadding(dp(10), dp(5), 0, dp(5)) }
        navigation.addView(categoryHeading)
        sidebar = RecyclerView(this).apply { layoutManager = TvFocus.Layout(this@MainActivity); preserveFocusAfterLayout = false; itemAnimator = null; setHasFixedSize(true); overScrollMode = View.OVER_SCROLL_NEVER; tag = "guide-categories" }
        sidebarAdapter = SidebarAdapter(this, { selectGuideCategory(it, enter = true) }, {
            if (store.guideAutoCategories) sidebarAdapter.focusedSection()?.takeUnless { it.header }?.let { selectGuideCategory(it, enter = false) }
            focusChannel()
        }, { openNavigation() }, { if (localOnly) localTab.requestFocus() else allChannelsTab.requestFocus() }, ::focusCategoryAt, ::highlightGuideCategory)
        sidebarAdapter.fastScroll = { store.guideFastScroll }
        sidebarAdapter.held = { position, section -> showFastScrollLabel(sidebar, HeldScroll.position(position, sidebarAdapter.itemCount) + "\n" + section.title) }
        sidebar.adapter = sidebarAdapter
        navigation.addView(sidebar, LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(navigation, LinearLayout.LayoutParams(dp(160), -1))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(content, LinearLayout.LayoutParams(0, -1, 1f))
        headerSurface = FrameLayout(this)
        headerArtwork = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = .7f; tag = "programme-artwork"; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; visibility = View.GONE }
        programmeArtwork = ProgrammeArtwork(headerArtwork)
        headerSurface.addView(headerArtwork, FrameLayout.LayoutParams(-1, -1))
        headerSurface.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xF50B1018.toInt(), 0x700B1018)) }, FrameLayout.LayoutParams(-1, -1))
        headerInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "guide-header" }
        channelInfo = text("", 20f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; typeface = AppFont.face(true) }
        headerInfo.addView(channelInfo, LinearLayout.LayoutParams(-1, -2))
        programmeInfo = text("Add a playlist in Settings to start watching.", 12f).apply { maxLines = 5; setTextColor(Color.LTGRAY) }
        headerInfo.addView(programmeInfo, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
        // What follows on the highlighted channel, in the space under the description.
        upNextInfo = text("", 12f).apply { tag = "guide-up-next"; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; visibility = View.GONE }
        headerInfo.addView(upNextInfo, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
        status = text("", 11f).apply { setTextColor(Color.LTGRAY); maxLines = 2 }
        headerInfo.addView(status, LinearLayout.LayoutParams(-1, -2))
        refreshBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; visibility = View.GONE; tag = "background-refresh" }; headerInfo.addView(refreshBar, LinearLayout.LayoutParams(-1, dp(2)))
        headerSurface.addView(headerInfo, FrameLayout.LayoutParams(-1, -1))
        content.addView(headerSurface, LinearLayout.LayoutParams(-1, dp(188)))
        timeline = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        filterInfo = text("", 11f).apply {
            setTextColor(Color.LTGRAY); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(8), 0)
        }
        timeline.addView(filterInfo, LinearLayout.LayoutParams(0, dp(30), 1f))
        val earlier = button("‹") { moveTime(focused ?: current, -1) }.apply { contentDescription = "Earlier on this channel"; tag = "guide-earlier" }
        nowButton = button("Now") { resetTime() }.apply { tag = "guide-now"; contentDescription = "Return this channel to live guide" }
        val later = button("›") { moveTime(focused ?: current, 1) }.apply { contentDescription = "Later on this channel"; tag = "guide-later" }
        listOf(earlier, nowButton, later).forEach { control ->
            control.setOnKeyListener { _, key, event -> when (key) {
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusChannel(); true }
                KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) { ++focusEpoch; if (localOnly) localTab.requestFocus() else allChannelsTab.requestFocus() }; true }
                else -> false
            } }
            timeline.addView(control)
        }
        content.addView(timeline, LinearLayout.LayoutParams(-1, dp(38)))
        times = TimeRuler(this) { guideTimeline.start((focused ?: current)?.id) }; content.addView(times, LinearLayout.LayoutParams(-1, dp(24)))
        emptyInfo = text("", 13f).apply { setPadding(dp(12), dp(24), dp(12), dp(24)); visibility = View.GONE }
        content.addView(emptyInfo)
        list = RecyclerView(this).apply { layoutManager = TvFocus.Layout(this@MainActivity); preserveFocusAfterLayout = false; itemAnimator = null; clipToPadding = false; overScrollMode = View.OVER_SCROLL_NEVER; tag = "channel-guide" }
        adapter = GuideAdapter(this, logos, { owner(it) }, { guide }, { favorites }, { guideTimeline.start(it.id) },
            { guideSearch.hideKeyboard(); if (::multiview.isInitialized && multiview.browsing) startMultiview(it) else {
                val playing = playingInGuide(it)
                if (!playing) tune(it)
                if (store.guideOpenFullscreen || playing) showGuide(false)
            } }, { channel ->
                toggleFavorite(channel)
            }, ::focusGuideRow, { channel, direction -> moveTime(channel, direction) }, { focusSidebar() }, { id, direction, repeating ->
                val now = android.os.SystemClock.uptimeMillis()
                if (!repeating) guideHoldStart = now
                lastGuideRepeat = if (repeating) now else -1L
                val index = adapter.positionOf(id)
                val step = direction * (if (store.guideFastScroll) HeldScroll.rows(if (repeating) now - guideHoldStart else 0L) else 1)
                if (index == 0 && direction < 0 && guideTimeline.ahead(id)) { ++focusEpoch; nowButton.requestFocus() }
                else if (index >= 0 && adapter.channels.isNotEmpty()) {
                    val target = if (store.guideLoopChannels) Math.floorMod(index + step, adapter.channels.size) else (index + step).coerceIn(adapter.channels.indices)
                    focusChannelAt(target)
                    if (repeating) showFastScroll(target)
                }
            })
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) { if (newState == RecyclerView.SCROLL_STATE_IDLE) scheduleEpg() }
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) { if (dy != 0) epgScrollDown = dy > 0 }
        })
        content.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        sportsPanel = SportsPanel(this, ::button, ::sportsSettings, { team ->
            if (sportsCalendar?.opened == true) dropSportsCalendar()
            ++sportsMatchEpoch; sportsMatchTask?.cancel(true); clearSportsPlayback()
            val previous = sportsTeam; val previousDate = SportsSchedule.selectedDate(previous); sportsTeam = team; store.sportsTeam = team.orEmpty()
            // Top games and My teams span every chosen league. Today keeps the league on screen, or spans every league when
            // none is (from Top games, or after OK on the chosen league again); a date returns to the last league.
            sportsBrowseLeague = when { spansLeagues(team) -> null; team == "today" -> sportsBrowseLeague; else -> sportsBrowseLeague ?: store.sportsLastLeague }; ensureSportsLeague()
            // Live now loads no team schedules, so leaving it asks again.
            if (team in SportsCatalog.byId || SportsSchedule.selectedDate(team) != previousDate || previous == "live" && team != "live") checkLiveSports(force = true)
            sportsPanel.loading(if (team == "followed") "Checking your teams…" else "Checking live games…"); scheduleSports()
        }, ::selectGame, ::showGameInfo, ::openSportsQuality, { focusSidebar() })
        sportsPanel.chooseDate = ::openSportsCalendar
        // Ready Sports' cards once startup has settled, so opening Sports does not build them all at once.
        handler.postDelayed({
            if (!closed && !sportsVisible) sportsPanel.prewarmCards()
            // RedZone's name patterns compile the first time Sports opens: 0.25 s on an onn 4K Pro's screen thread. Do it here.
            if (!closed) sportsDestinationWorker.execute { runCatching { SportsDestinations.redZoneDay } }
        }, 8000)
        sportsPanel.leagueSelected = ::selectSportsLeague
        sportsPanel.leagueHeld = ::toggleSportsLeague
        sportsPanel.cardsReady = { queueSportsPrefetch(); syncReplayDiscovery() }
        sportsPanel.scorePresentation = ::presentScore
        sportsPanel.streamSource = ::owner; sportsPanel.streamFavorites = { favorites }
        sportsPanel.watchChannel = { channel ->
            if (::multiview.isInitialized && multiview.browsing) startMultiview(channel) else {
                val isRedZone = sportsPanel.redZoneResults
                val game = sportsResults?.takeIf { result -> result.channels.any { it.id == channel.id && it.url == channel.url } }
                val traces = performanceOverlay?.sports
                val trace = if (traces != null && game != null) traces.forGame(game.game.key) else null
                clearSportsPlayback()
                if (channel.id != current?.id || !hasPlayedChannel || player.playbackState != Player.STATE_READY || player.playerError != null) tune(channel, trace)
                else trace?.finish("already playing")
                watchingSports = game; watchingRedZone = isRedZone; showGuide(false)
            }
        }
        sportsPanel.secondChannel = ::startMultiview
        sportsPanel.hasReminder = reminders::has
        sportsPanel.toggleReminder = { game ->
            runCatching { reminders.toggle(game) }.onSuccess { enabled -> saveGameReminders(); reminderCheckedAt = 0; toast(if (enabled) "Reminder set · ${GuideClock.sportsDate(game.start)}" else "Reminder removed") }.onFailure { toast("Up to 64 upcoming game reminders can be saved") }
        }
        sportsPanel.watchBest = { selectGame(it, autoWatch = true) }
        sportsPanel.playOnSelection = { store.sportsAutoPlay && !(::multiview.isInitialized && multiview.browsing) }
        sportsPanel.playingStream = { playbackGame()?.let { context -> current?.let { context.game.teams.mapTo(hashSetOf()) { team -> team.id } to channelLabel(it) } } }
        // A card that says "Playing now" found no stream of its own: OK returns to the game already playing, full screen.
        sportsPanel.returnToPlaying = {
            Diagnostics.action("Sports card: already playing · full screen")
            // Watching it from Sports now: Channel +/- steps through games and the arrows open the games bar.
            if (watchingSports == null) watchingSports = playbackGame(immediate = true)
            showGuide(false)
        }
        sportsPanel.findRedZone = { findRedZone(false) }
        sportsPanel.watchCoverage = ::playCoverage
        sportsPanel.chooseCoverage = { item -> sportsPanel.showCoverageStreams(item, coverageChoices(item)) { channelLabel(it) + " · " + it.qualityLabel(videoInfo[it.id]) } }
        sportsPanel.watchRedZone = { findRedZone(true) }
        sportsPanel.setSpoilers(spoilers())
        sportsPanel.watchReplay = ::playSportsReplay
        sportsPanel.presentationChanged = { if (guideVisible && sportsVisible) layoutGuideSurface() }
        content.addView(sportsPanel, LinearLayout.LayoutParams(-1, 0, 1f))
        remoteHint = text("", 10f).apply {
            tag = "guide-remote-hint"; setTextColor(Color.LTGRAY)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        content.addView(remoteHint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        previewCaption = text("Select a channel", 10f).apply { setBackgroundColor(0xCC0B1018.toInt()); setPadding(dp(6), dp(2), dp(6), dp(2)); tag = "preview-caption"; isFocusableInTouchMode = true; isClickable = true; setOnClickListener { if (current != null) showGuide(false) }; setOnFocusChangeListener { _, focused -> setTextColor(if (focused) GuideTheme.focusText else Color.WHITE); setBackgroundColor(if (focused) GuideTheme.current.accent else 0xCC0B1018.toInt()) }; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        root.addView(previewCaption, FrameLayout.LayoutParams(dp(320), dp(20), Gravity.TOP or Gravity.END).apply { topMargin = dp(178); marginEnd = dp(18) })
        nowPlaying = NowPlayingBanner(this)
        root.addView(nowPlaying, FrameLayout.LayoutParams(dp(480), -2, Gravity.BOTTOM or Gravity.START).apply { marginStart = dp(24); bottomMargin = dp(24) })
        favoriteFeedback = text("", 12f).apply { tag = "favorite-feedback"; visibility = View.GONE; background = GuideTheme.glass(resources.displayMetrics.density); setPadding(dp(16), dp(10), dp(16), dp(10)); elevation = dp(10).toFloat(); clipToOutline = true }
        root.addView(favoriteFeedback, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(30) })
        reminderBanner = GameReminderBanner(this, ::button, ::watchGameReminder, ::dismissGameReminder)
        root.addView(reminderBanner, FrameLayout.LayoutParams(dp(420), -2, Gravity.BOTTOM or Gravity.END).apply { marginEnd = dp(24); bottomMargin = dp(24) })
        gameWatchPanel = GameWatchPanel(this, ::button, ::cancelReminderWatch)
        root.addView(gameWatchPanel, FrameLayout.LayoutParams(-1, -1))
        playbackLoading = TuningBar(this).apply {
            isIndeterminate = true; visibility = View.GONE; tag = "playback-status"
            indeterminateTintList = android.content.res.ColorStateList.valueOf(GuideTheme.current.accent)
        }
        root.addView(playbackLoading, FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM))
        loadingPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(10)); setBackgroundColor(0xF20B1018.toInt()); visibility = View.GONE; tag = "import-progress" }
        loadingText = text("Loading playlist…", 11f); loadingPanel.addView(loadingText)
        loadingBar = TuningBar(this).apply { max = 100; isIndeterminate = true }; loadingPanel.addView(loadingBar, LinearLayout.LayoutParams(-1, dp(10)))
        root.addView(loadingPanel, FrameLayout.LayoutParams(dp(300), -2, Gravity.BOTTOM or Gravity.END).apply { marginEnd = dp(20); bottomMargin = dp(16) })
        retryPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(20), dp(24), dp(20)); setBackgroundColor(0xF20B1018.toInt()); visibility = View.GONE; tag = "playback-retry" }
        playbackError = text("", 14f); retryPanel.addView(playbackError, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
        val retryActions = LinearLayout(this)
        retryActions.addView(button("Retry") {
            if (onDemand != null) {
                resetTitleStartup()
                playAttempt()
            } else current?.let { tune(it) }
        })
        retryActions.addView(button("Start over") {
            demandPosition = 0; demandPaused = false; resetTitleStartup(); playAttempt()
        }.apply { tag = "playback-retry-start"; visibility = View.GONE })
        retryActions.addView(button("Versions", ::showPlaybackVersions).apply { tag = "playback-retry-versions"; visibility = View.GONE })
        retryActions.addView(button("Library", ::stopDemandToLibrary).apply { tag = "playback-retry-library"; visibility = View.GONE })
        retryActions.addView(button("Other game streams") { showSportsAlternatives("Choose another stream for this game") }.apply { tag = "sports-other-streams"; visibility = View.GONE })
        retryActions.addView(button("Guide") { retryPanel.visibility = View.GONE; returnToLive() }.apply { tag = "playback-retry-guide" }); retryPanel.addView(retryActions)
        root.addView(retryPanel, FrameLayout.LayoutParams(dp(560), -2, Gravity.CENTER))
        details = PlaybackDetails(this, ::button, { closeDetails(); showGuide(true) }, ::recallPrevious, {
            current?.let { channel -> toggleFavorite(channel); refreshDetails() }
        }, { tracks(C.TRACK_TYPE_TEXT) }, { current?.let { openCatchup(it) } }, { closeDetails(); current?.let(::startMultiview) }, { channel -> closeDetails(); tune(channel); showGuide(false) }, { channel -> closeDetails(); startMultiview(channel) }, ::showOtherGameStreams, ::watchVodFromBeginning, ::openScoreStrip, ::watchFromStart)
        root.addView(details, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { marginStart = dp(18); marginEnd = dp(18); bottomMargin = dp(16) })
        scoreStrip = SportsScoreStrip(this, ::button, ::selectOverlayGame,
            { cancelScoreTune(); scoreStripOpen = false; root.isFocusableInTouchMode = true; root.requestFocus(); syncScoreStrip() },
            { store.scoreOverlayPinned = false; cancelScoreTune(); scoreStripOpen = false; scoreStrip.suspend(); root.isFocusableInTouchMode = true; root.requestFocus() }).also { it.scorePresentation = ::presentScore }
        root.addView(scoreStrip, FrameLayout.LayoutParams(-1, dp(64), Gravity.BOTTOM).apply { marginStart = dp(18); marginEnd = dp(18); bottomMargin = dp(18); topMargin = dp(18) })
        demandControls = OnDemandControls(this, ::button, { if (player.playbackState == Player.STATE_ENDED) { demandPosition = 0; demandPaused = false; playAttempt() } else { demandPaused = player.playWhenReady; player.playWhenReady = !demandPaused }; showDemandControls() },
            { position -> seekDemand(position, absolute = true) }, { seekDemand(0, absolute = true) }, { tracks(C.TRACK_TYPE_TEXT) }, { tracks(C.TRACK_TYPE_AUDIO) },
            { onDemand?.let { library.next(it) }?.let { library.playNext(it) } }, { reopenLibrary() }, { if (startOver != null) goLive() else returnToLive() }, ::stopDemandToLibrary, ::showPlaybackVersions)
        root.addView(demandControls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { marginStart = dp(18); marginEnd = dp(18); bottomMargin = dp(16) })
        library = LibraryController(this, store, ::button, { sources.firstOrNull { it.id == browsePlaylist && it.enabled } ?: source }, { guide }, ::playOnDemand, ::closeLibrary, { id -> sources.firstOrNull { it.id == id && it.enabled } }, { channel -> owner(channel) }, ::enabledSources, { jellyfinServers.firstOrNull() })
        library.panel.navigation = { ++focusEpoch; (if (library.browsingCatchup) guideMode else libraryButton).requestFocus() }
        library.catchupClosed = ::returnToLiveChannel
        // A media server's Home is read once live TV has settled, so Library opens on it without a wait.
        handler.postDelayed({ if (!isFinishing && !isDestroyed) library.prefetchServerHome() }, 8000)
        library.historyMoved = ::scheduleEpg
        library.panel.channelMoved = ::scheduleEpg
        idleBrowse = IdleBrowse(this, workers.pool("idle-browse", background = true), library.repository) { scores ->
            if (liveSportsDay == null && !liveSportsChecking && (scores.checked >= liveSports.checked || scores.leagues.any { it !in liveSports.leagues })) {
                liveSports = liveSports.mergeRefresh(scores)
            }
        }
        library.panel.globalSearch = { text -> openSearch(text, fromLibrary = true) }
        library.catalogChanged = { if (details.isVisible) refreshDetails() }
        guidePanel.removeView(guideSearch)
        searchPanel = PlaylistSearchPanel(this, guideSearch, ::button, ::openNavigation).apply {
            backgroundContent = guidePanel
            resultChosen = { chosen -> if (chosen.isNotBlank()) store.recentSearches = listOf(chosen) + store.recentSearches; recent = store.recentSearches }
        }
        root.addView(searchPanel, FrameLayout.LayoutParams(-1, -1))
        vodStartPanel = VodStartPanel(this, ::button, { closeVodStart() }, {
            val series = vodSeriesChoice
            closeVodStart(restore = false)
            if (series == null) openLibrary() else { library.openSearchResult(series); root.bringChildToFront(library.panel); showNavigation("library") }
        }, { vodMode = "series"; requestVodStart() }, { requestVodStart() }).apply { backgroundContent = guidePanel }
        root.addView(vodStartPanel, FrameLayout.LayoutParams(-1, -1))
        playlistSearch = PlaylistSearch(store, library.repository, ::enabledSources) { items, busy, warning ->
            if (started && vodRequest != null && vodStartPanel.isVisible) renderVodStart(items, busy, warning)
            else if (started && searchPanel.isVisible) { searchedDemand = items; searchLoading = busy; searchWarning = warning; renderPlaylistSearch() }
        }
        playlistSearch.stateChanged = { if (details.isVisible) refreshDetails() }
        library.archiveLoaded = { selected, channel, entries ->
            if (owner(channel)?.id == selected.id) {
                source?.let { replayDiscovery?.remember(it, generation, guide, mapOf(channel.id to entries)) }
                val key = guide.key(channel)
                // A provider archive belongs to one stream. Do not spread it to shared XMLTV variants.
                if (key == channel.id || guide.channels.count { guide.key(it) == key } == 1) {
                    guide = guide.copy(programmes = guide.programmes + (key to GuideHistory.merge(guide.programmes[key].orEmpty(), entries, channel.catchupDays, System.currentTimeMillis())))
                    cancelEpgSave(); handler.postDelayed(cacheEpg, 30000)
                    adapter.refreshRows(); scheduleSports()
                }
            }
        }
        library.panel.setPadding(dp(DOCK_INSET_DP), dp(18), dp(24), dp(18))
        root.addView(library.panel, FrameLayout.LayoutParams(-1, -1))
        root.addView(library.calendar, FrameLayout.LayoutParams(-1, -1))
        root.addView(navigationRail, FrameLayout.LayoutParams(dp(NavigationRail.NARROW_DP), -1, Gravity.START).apply { marginStart = dp(14); topMargin = dp(18); bottomMargin = dp(14) })
        dockHint = View(this).apply {
            tag = "navigation-handle"; contentDescription = "Left for navigation"; isClickable = true
            background = GradientDrawable().apply { setColor(0x80FFFFFF.toInt()); cornerRadius = dp(3).toFloat() }
            setOnClickListener { openNavigation() }
        }
        root.addView(dockHint, FrameLayout.LayoutParams(dp(4), dp(34), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(5) })
        navigationRail.expansionChanged = ::updateDockHint
        applyDockPreference(); applyTheme(); updateTimes(); showGuide(true)
    }
    private fun openLibrary() = openBrowser(false)
    /** The channels around [channel] as the guide lists them: the category, Favorites, Local or All channels last browsed. */
    private fun historySection(channel: Channel): LibraryController.HistorySection {
        val listed = adapter.channels
        val here = listed.any { it.id == channel.id }
        // A channel from Sports, Search or a number may not be in that list: its own category stands in.
        val channels = if (here) listed else guide.channels.filter { it.group == channel.group && it.playlistId == channel.playlistId && !it.media }
        val title = if (!here) channel.group.ifBlank { "Channels" } else if (query.isNotBlank()) "Search" else if (localOnly) "Local" else if (favoritesOnly) "Favorites" else group ?: "All channels"
        return LibraryController.HistorySection(title, channels, channel.id) { chosen ->
            library.dismiss(); if (chosen.id != current?.id || onDemand != null) tune(chosen); showGuide(false)
        }
    }
    private fun openCatchup(channel: Channel? = null) = openBrowser(true, channel)
    private fun openBrowser(archive: Boolean, channel: Channel? = null, history: Boolean = false) {
        showGuide(false); nowPlaying.hide(immediate = true); demandControls.visibility = View.GONE
        Diagnostics.action(if (history) "Programme list opened" else if (archive) "Catch-up opened" else "Library opened")
        root.bringChildToFront(library.panel)
        if (settingsPanel?.opened == true) hideSettings()
        if (archive) { if (channel != null && history) library.openHistory(channel, historySection(channel)) else if (channel != null) library.openCatchup(channel, direct = true) else library.open("catchup") } else { library.selectPlaylist(sources.firstOrNull { it.id == browsePlaylist && it.enabled } ?: source); library.resume() }
        showNavigation(if (archive) "guide-mode" else "library")
        fadeIn(library.panel)
    }
    /** A short fade when switching between Guide, Sports and Library, when Settings › Theme asks for one. */
    private fun fadeIn(view: View) { view.animate().cancel(); if (Motion.panel == 0L) { view.alpha = 1f; return }; view.alpha = 0f; view.animate().alpha(1f).setDuration(Motion.panel).start() }
    private fun reopenLibrary() {
        saveDemandProgress(); player.pause(); demandPaused = true; demandControls.visibility = View.GONE; library.reopen(onDemand); root.bringChildToFront(library.panel); showNavigation("library")
    }
    private fun closeLibrary() {
        library.dismiss(); retryPanel.visibility = View.GONE; Diagnostics.action("Library closed")
        // Browsing must never replace or reopen the stream that is already playing.
        if (player.currentMediaItem != null && player.playbackState != Player.STATE_IDLE) {
            if (onDemand != null) player.playWhenReady = !demandPaused
            showGuide(false); if (onDemand != null) showDemandControls()
        } else showGuide(true)
    }
    private fun stopDemandToLibrary() {
        if (startOver != null) { goLive(); return }
        if (onDemand?.kind == "catchup") { returnToLiveChannel(); return }
        val item = onDemand ?: return
        saveDemandProgress(); clearLastViewing(); cancelPlaybackCallbacks(); clearSportsPlayback()
        onDemand = null; current = null; hasPlayedChannel = false; firstFrame = false; demandSubtitleMode = null
        ++playbackToken; expectedMediaId = ""; playbackUrl = ""
        handler.removeCallbacks(demandTick); handler.removeCallbacks(hideDemandControls)
        player.stop(); player.clearMediaItems(); frameRates.clear()
        playbackLoading.visibility = View.GONE; retryPanel.visibility = View.GONE; demandControls.visibility = View.GONE
        sportsVisible = false; applyFilter(); showGuide(false); nowPlaying.hide(immediate = true)
        // A title picked in Search returns to what Search opened (a movie's details, a series' episodes), or to the results.
        val back = searchReturn; val entry = library.searchEntry
        if (back != null && back.channel == null && entry != null) {
            if (entry.kind == "episode") returnToSearch(back) else { library.reopenSearchEntry(); root.bringChildToFront(library.panel); showNavigation("library") }
            return
        }
        library.reopen(item); root.bringChildToFront(library.panel); showNavigation("library")
    }
    private fun playOnDemand(item: OnDemand, position: Long) = playOnDemand(item, position, null)
    /** [from] is set for Watch from start, before the controls first draw (they show how far behind live it is). */
    private fun playOnDemand(item: OnDemand, position: Long, from: StartOver?, fallback: Boolean = false, paused: Boolean = false) {
        startOver = from; startOverTask?.cancel(true); startOverTask = null; startOverSeek = null; handler.removeCallbacks(applyStartOverSeek)
        voiceInput.stop(); if (multiview.active) multiview.close()
        clearSportsPlayback(); stopSportsPrefetch(); watchingSports = null
        sportsReplayGame = null
        val selected = owner(item) ?: return
        if (!selected.enabled || !Network.allowed(item.url, selected.allowHttp)) { toast("This title needs an enabled playlist with HTTP or HTTPS playback allowed"); return }
        performanceOverlay?.sports?.tune(null)
        performanceOverlay?.tune()
        playlistSearch.pause(cancel = true)
        saveDemandProgress(); closeDetails(); cancelPlaybackCallbacks()
        startupPlaybackPending = false
        watchingRedZone = false; onDemand = item.copy(playlistId = selected.id); demandPosition = position; demandPaused = paused; demandSubtitleMode = null
        hasPlayedChannel = false; firstFrame = false; lastVideoInfo = null; alternateUsed = false; reconnects = ReconnectBudget()
        if (fallback) serverRetried = false else resetTitleStartup()
        playbackUrl = item.url; retryPanel.visibility = View.GONE
        player.volume = 1f
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverrides().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).build(); applyCaptionPreference(); applySubtitleAppearance()
        showGuide(false); if (started) playAttempt(); showDemandControls()
        handler.removeCallbacks(demandTick); handler.postDelayed(demandTick, 1000)
    }
    private fun saveDemandProgress(ended: Boolean = false) {
        val item = onDemand ?: return; val selected = owner(item) ?: return
        // A failed open can leave Media3 at zero. Keep the requested resume point for the fresh link or next copy.
        if (openingServer()) return
        if (!::player.isInitialized || player.currentMediaItem?.mediaId?.startsWith("${item.id}:") != true) return
        if (player.currentMediaItem?.mediaId == expectedMediaId && player.playbackState != Player.STATE_IDLE) demandPosition = player.currentPosition.coerceAtLeast(0)
        rememberTitle(ended)
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        if (item.kind != StartOvers.KIND && (ended || duration > 0 && demandPosition >= maxOf(10000L, duration - 30000L))) library.completed(item)
        // A server title's progress lives on the server, also when a playlist's copy of it plays (server links can carry its
        // sign-in, so they are not saved here).
        if (item.kind in setOf("movie", "episode") && Jellyfin.native(item.id) == null && jellyfinReport == null) { val position = demandPosition; cacheWrites.execute { runCatching { store.saveWatchProgress(selected, item, position, duration, ended) } } }
        // The server hears about a version once its picture has started, never about one that failed to open.
        if (jellyfinReport != null && (firstFrame || jellyfinStarted)) {
            val position = demandPosition; jellyfinReport?.let { Jellyfin.watched(Jellyfin.PREFIX + it.item, position, duration, ended) }
            val paused = !player.playWhenReady; val first = !jellyfinStarted; jellyfinStarted = true
            reportJellyfin { if (first) Jellyfin.started(it, position) else Jellyfin.progress(it, position, paused) }
            if (ended) { reportJellyfin { Jellyfin.stopped(it, position) }; jellyfinStarted = false }
        }
    }
    /** Where a From start skip is going: presses within a moment add up into one new request. */
    private var startOverSeek: Long? = null
    private val applyStartOverSeek = Runnable {
        val playing = startOver; val time = startOverSeek; startOverSeek = null
        if (closed || playing == null || time == null || onDemand?.kind != StartOvers.KIND) return@Runnable
        val now = System.currentTimeMillis()
        if (now - time < StartOvers.CAUGHT_UP_MS) { goLive(); briefNotice("Caught up · Live"); return@Runnable }
        Diagnostics.action("From start: asking from ${(time - playing.opens) / 1000} s in")
        playStartOver(playing.at(time, later = time > playing.reached(player.currentPosition), now = now), startOverStreams, 0)
    }
    private fun seekDemand(position: Long, absolute: Boolean = false) {
        startOver?.takeIf { onDemand?.kind == StartOvers.KIND }?.let { playing ->
            val now = System.currentTimeMillis()
            val from = startOverSeek ?: playing.reached(player.currentPosition)
            startOverSeek = (if (absolute) playing.opens + position else from + position).coerceIn(playing.opens, maxOf(playing.opens, now))
            handler.removeCallbacks(applyStartOverSeek); handler.postDelayed(applyStartOverSeek, 700); showDemandControls(); return
        }
        if (onDemand == null || !player.isCurrentMediaItemSeekable) return
        val target = (if (absolute) position else player.currentPosition + position).coerceIn(0, player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        player.seekTo(target); demandPosition = target; showDemandControls()
    }
    private fun refreshDemandControls() {
        val item = onDemand ?: return
        // From start counts from the programme's start up to the live edge, whatever length the provider's archive reports.
        startOver?.takeIf { item.kind == StartOvers.KIND }?.let { playing ->
            val now = System.currentTimeMillis(); val reached = startOverSeek ?: playing.reached(player.currentPosition)
            demandControls.update(item, reached - playing.opens, StartOvers.edge(now) - playing.opens, player.isPlaying, true, false, false, lastVideoInfo?.label().orEmpty(), (now - reached).coerceAtLeast(0), message = audioWarning())
            return
        }
        demandControls.update(item, player.currentPosition, player.duration, player.isPlaying, player.isCurrentMediaItemSeekable, library.next(item) != null, player.playbackState == Player.STATE_ENDED, demandSource(item, lastVideoInfo?.label().orEmpty()),
            startOver?.behind(player.currentPosition, System.currentTimeMillis()), starting = !firstFrame && player.playWhenReady && player.playbackState != Player.STATE_ENDED,
            buffered = player.bufferedPosition, message = when {
                player.playbackState == Player.STATE_BUFFERING && firstFrame && player.playWhenReady -> Traffic.explain(player.totalBufferedDuration)
                unplayableAudio.isNotBlank() && item.kind in setOf("movie", "episode") ->
                    "This TV can’t play $unplayableAudio audio. Choose Versions to try another copy."
                else -> audioWarning()
            })
    }
    private fun showDemandControls() {
        // A switch dismisses the window synchronously. The dismiss listener runs on the next
        // main-loop turn, so a paused copy needs its controls before that callback clears the field.
        if (onDemand == null || library.opened || settingsPanel?.opened == true || versionPicker?.isShowing == true) return
        val hadFocus = demandControls.hasFocus()
        refreshDemandControls(); demandControls.reveal(); root.bringChildToFront(demandControls); if (!hadFocus) demandControls.pause.requestFocus()
        handler.removeCallbacks(hideDemandControls)
        if (player.isPlaying) handler.postDelayed(hideDemandControls, 8000)
    }
    private fun returnToLive() {
        sportsReplayGame = null
        sportsVisible = false; applyFilter()
        library.dismiss(); retryPanel.visibility = View.GONE
        val channel = current
            ?: store.recentFeeds.firstNotNullOfOrNull { id -> guide.channels.firstOrNull { !it.media && it.id == id } }
            ?: source?.let { selected ->
                val saved = playlists.key(selected.id, store.last(selected))
                guide.channels.firstOrNull { !it.media && it.id == saved }
            } ?: adapter.channels.firstOrNull { !it.media }
        if (channel != null) tune(channel) else { saveDemandProgress(); onDemand = null; player.stop(); demandControls.visibility = View.GONE; handler.removeCallbacks(demandTick) }
        showGuide(true)
    }
    private fun returnToLiveChannel() {
        library.dismiss(); retryPanel.visibility = View.GONE
        if (onDemand != null) returnToLive()
        showGuide(false)
    }
    private fun toggleFavorite(channel: Channel) {
        val selected = owner(channel) ?: return
        store.toggleFavorite(selected, channel)
        favorites = if (channel.id in favorites) favorites - channel.id else favorites + channel.id
        applyFilter(); adapter.refreshRows()
        favoriteFeedback.animate().cancel(); handler.removeCallbacks(hideFavoriteFeedback)
        favoriteFeedback.text = if (channel.id in favorites) "Added to Favorites · ${channel.name}" else "Removed from Favorites · ${channel.name}"
        favoriteFeedback.alpha = 1f; favoriteFeedback.visibility = View.VISIBLE; root.bringChildToFront(favoriteFeedback)
        favoriteFeedback.announceForAccessibility(favoriteFeedback.text)
        handler.postDelayed(hideFavoriteFeedback, 2200)
    }
    private fun dismissSearch() {
        if (::searchPanel.isInitialized) searchPanel.dismiss()
        cancelResultSearch()
        if (::playlistSearch.isInitialized) playlistSearch.pause()
    }
    private fun clearGuideSearch() {
        dismissSearch()
        handler.removeCallbacks(filterSearch); query = ""; guideSearch.setQuery(""); guideSearch.hideKeyboard(); guideSearch.visibility = View.GONE
        if (::voiceInput.isInitialized) voiceInput.stop()
        voiceSearchPending = false
    }
    private fun openScoreStrip() {
        if (current == null || onDemand != null || multiview.active) return
        closeDetails(); store.scoreOverlayPinned = true; scoreStripOpen = true; syncScoreStrip(); scoreStrip.enter()
    }
    private fun suspendSportsOverlay() {
        if (!::scoreStrip.isInitialized) return
        cancelScoreTune(); scoreStripOpen = false; scoreStripEntryPressed = false; scoreStrip.suspend()
    }
    private fun selectOverlayGame(game: SportsGame) {
        if (game.state == "post") {
            selectSportsLeague(game.leagueId)
            suspendSportsOverlay(); sportsVisible = true; clearGuideSearch(); applyFilter(); showGuide(true)
            showGameInfo(game); sportsPanel.openGameActions(game)
        } else {
            scoreStripLoading = game.key; scoreStrip.tuning(game.key, "Finding stream…"); selectSportsGame(game, true, fromScores = true)
        }
    }
    private fun cancelScoreTune() {
        if (scoreStripLoading != null) { ++sportsMatchEpoch; sportsMatchTask?.cancel(true); scoreStripLoading = null }
        if (::scoreStrip.isInitialized) scoreStrip.tuning(null)
    }
    private fun syncScoreStrip() {
        scheduleScoreDelay()
        if (!::scoreStrip.isInitialized || !::library.isInitialized) return
        val show = started && !closed && !guideVisible && current != null && onDemand == null && !multiview.active && !details.isVisible &&
            settingsPanel?.opened != true && sportsCalendar?.opened != true && !library.opened && !searchPanel.isVisible && !vodStartPanel.isVisible && !retryPanel.isVisible &&
            !reminderBanner.isVisible && !gameWatchPanel.isVisible && (scoreStripOpen || store.scoreOverlayPinned)
        if (!show) { if (scoreStrip.isVisible) { cancelScoreTune(); scoreStripOpen = false; scoreStrip.suspend() }; return }
        val wasVisible = scoreStrip.isVisible
        val gravity = if (store.scoreOverlayPosition == "Top") Gravity.TOP else Gravity.BOTTOM
        val layout = scoreStrip.layoutParams as FrameLayout.LayoutParams
        if (layout.gravity != gravity) { layout.gravity = gravity; scoreStrip.layoutParams = layout }
        scoreStrip.enterHint = gamesBarHint() + " Browse"; scoreStrip.hideAfterMs = store.gamesBarHideSeconds * 1000L; scoreStrip.present()
        if (!wasVisible) root.bringChildToFront(scoreStrip)
        // Only a bar that just opened clears the banner; a pinned bar keeps it, placed above (see [showNowPlaying]).
        if (gravity == Gravity.BOTTOM && !wasVisible) nowPlaying.hide(immediate = true)
        updateScoreStrip(); checkLiveSports()
    }
    private fun updateScoreStrip() {
        if (!::scoreStrip.isInitialized || !scoreStrip.isVisible) return
        rememberScores(liveSports)
        val now = System.currentTimeMillis(); val leagues = store.sportsLeagues; val followed = store.followedTeams
        val preferences = leagues.sorted().joinToString() + followed.sorted().joinToString() + watchingSports?.game?.key.orEmpty() + liveSportsChecking + liveSportsDay + spoilers()
        if (scoreStripSnapshot === liveSports && scoreStripPreferences == preferences && now < scoreStripRefreshAt) return
        scoreStripSnapshot = liveSports; scoreStripPreferences = preferences; scoreStripRefreshAt = now + 30000
        val games = if (liveSportsDay == null) SportsScoreStrip.liveGames(liveSports, leagues, followed, now, ::presentScore) else emptyList()
        scoreStrip.submit(games, watchingSports?.game?.key, liveSportsChecking || liveSportsDay != null, spoilers())
    }
    private fun switchMode(sports: Boolean) {
        clearGuideSearch(); sportsVisible = sports
        // Leagues are chosen during first-run setup; anyone who skipped it starts with the pro leagues.
        if (sports && !store.sportsLeaguesChosen) store.sportsLeagues = OnboardingPanel.DEFAULT_LEAGUES
        if (sports) {
            sportsExtrasNotBefore = android.os.SystemClock.uptimeMillis() + 3500
            Diagnostics.sportsOpened("Sports chosen · ${liveSports.events.size} games in memory${if (liveSportsChecking) " · scoreboard loading" else ""}")
            sportsWarmWaits.clear(); sportsWarmStarted = false; sportsWarmNoted = emptySet()
            stopSportsBackground()
            ensureSportsLeague()
            sportsPanel.loading("Finding live games…")
            showGuideSection()
        } else applyFilter()
        showGuide(true)
    }
    private fun moveTime(channel: Channel?, amount: Int) {
        channel ?: return
        guideTimeline.move(channel.id, amount); focused = channel; updateTimes(); adapter.refreshRows(); showInfo(channel); scheduleEpg()
    }
    private fun resetTime() {
        guideTimeline.reset((focused ?: current)?.id); updateTimes(); adapter.refreshRows(); (focused ?: current)?.let(::showInfo); scheduleEpg()
    }
    private var lastGuideRepeat = -1L
    private var guideHoldStart = 0L
    private var fastScrollLabel: TextView? = null
    private var fastScrollOwner: RecyclerView? = null
    private val hideFastScroll = Runnable { fastScrollLabel?.visibility = View.GONE; fastScrollOwner = null }
    private fun clearFastScroll() {
        handler.removeCallbacks(hideFastScroll)
        hideFastScroll.run()
    }
    /**
     * While Up or Down is held in the guide, a large label that stays still says where the cursor is (issue #14): the
     * rows race past faster than a TV can draw text sharply.
     */
    private fun showFastScroll(position: Int) {
        val channel = adapter.channels.getOrNull(position) ?: return
        showFastScrollLabel(list, HeldScroll.position(position, adapter.channels.size) + "\n" + channel.name)
    }
    private fun showFastScrollLabel(owner: RecyclerView, text: String) {
        fastScrollOwner = owner
        val label = fastScrollLabel ?: TextView(this).apply {
            tag = "guide-fast-scroll"; textSize = 26f; typeface = AppFont.face(true); setTextColor(Color.WHITE); gravity = Gravity.CENTER
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(22), dp(14), dp(22), dp(14))
            background = GuideTheme.glass(resources.displayMetrics.density); elevation = dp(16).toFloat()
            root.addView(this, FrameLayout.LayoutParams(dp(360), -2, Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(48) })
        }.also { fastScrollLabel = it }
        label.text = text
        if (label.visibility != View.VISIBLE) { label.visibility = View.VISIBLE; root.bringChildToFront(label) }
        handler.removeCallbacks(hideFastScroll); handler.postDelayed(hideFastScroll, 700)
    }
    private val settledGuideHeader = Runnable {
        if (started && guideVisible && !sportsVisible && list.hasFocus()) focused?.let(::showInfo)
    }
    private fun focusGuideRow(channel: Channel) {
        focused = channel
        handler.removeCallbacks(settledGuideHeader)
        val idle = android.os.SystemClock.uptimeMillis() - lastGuideRepeat
        if (lastGuideRepeat >= 0 && idle < 100) handler.postDelayed(settledGuideHeader, 100 - idle)
        else showInfo(channel)
        updateTimes()
        scheduleEpg()
    }
    private fun focusChannel() {
        if (sportsVisible) { ++focusEpoch; sportsPanel.focusGames(entering = true); return }
        val index = adapter.positionOf((focused ?: current)?.id).takeIf { it >= 0 }
            ?: adapter.positionOf(current?.id).coerceAtLeast(0)
        focusChannelAt(index)
    }
    private fun focusChannelAt(position: Int) {
        if (position !in adapter.channels.indices) return
        focusListRow(list, position)
    }
    private fun showNavigation(key: String) {
        navigationRail.contentHasFocus = key == "sports-mode" && guideVisible && sportsVisible
        navigationRail.visibility = View.VISIBLE; navigationRail.activate(key); root.bringChildToFront(navigationRail); navigationRail.focusChanged(navigationRail.hasFocus()); updateDockHint()
    }
    private fun openSection(sports: Boolean) {
        hideSettings()
        if (library.opened) library.dismiss()
        if (onDemand != null) returnToLive()
        if (sports) { sportsTeam = "live"; sportsBrowseLeague = null; liveSportsQuickRetries = SPORTS_QUICK_RETRIES }
        switchMode(sports)
        fadeIn(if (sports) sportsPanel else list)
        // After the league reset in switchMode, which cancels a pending entry: games take the cursor once they load.
        if (sports) sportsPanel.home()
    }
    private fun enterNavigationContent() {
        // Right returns to the current screen. Only OK activates a highlighted destination.
        when {
            ::searchPanel.isInitialized && searchPanel.isVisible -> searchPanel.focusResults()
            settingsPanel?.opened == true -> settingsPanel?.focusNavigation()
            library.opened -> library.panel.focusToolbar()
            sportsVisible -> sportsPanel.focusHero()
            else -> focusChannel()
        }
    }
    private fun applyDockPreference() {
        val inset = if (store.hiddenDock) 24 else DOCK_INSET_DP
        guidePanel.setPadding(dp(inset), dp(18), dp(18), dp(14))
        library.panel.setPadding(dp(inset), dp(18), dp(24), dp(18))
        settingsPanel?.setPadding(dp(if (store.hiddenDock) 28 else DOCK_INSET_DP), dp(24), dp(24), dp(24))
        navigationRail.configure(store.hiddenDock); updateDockHint()
    }
    private fun updateDockHint() {
        if (!::dockHint.isInitialized) return
        // The menu draws over the screen when it opens; the screen keeps its place instead of being pushed aside.
        val inset = if (!store.hiddenDock) DOCK_INSET_DP else 24
        guidePanel.setPadding(dp(inset), dp(18), dp(18), dp(14))
        if (::library.isInitialized) library.panel.setPadding(dp(inset), dp(18), dp(24), dp(18))
        dockHint.isVisible = navigationRail.isVisible && store.hiddenDock && !navigationRail.expanded && !navigationRail.moving
        if (dockHint.isVisible) root.bringChildToFront(dockHint)
    }
    private fun cancelCategoryPreview() { handler.removeCallbacks(previewCategory); pendingCategory = null }
    private fun highlightGuideCategory(section: GuideSection, hasFocus: Boolean) {
        if (!hasFocus) { if (pendingCategory?.key == section.key) cancelCategoryPreview(); return }
        cancelCategoryPreview()
        updateGuideHint()
        // Playlist headers expand/collapse only on OK; browsing never changes playback.
        if (store.guideAutoCategories && !section.header) { pendingCategory = section; handler.postDelayed(previewCategory, 140) }
    }
    private fun selectGuideCategory(section: GuideSection, enter: Boolean) {
        cancelCategoryPreview()
        if (section.header) { if (enter) { store.setPlaylistCollapsed(section.playlist, !store.playlistCollapsed(section.playlist)); updateGroups() }; return }
        val playlist = section.playlist.takeIf { it.isNotBlank() }
        val category = section.category ?: section.key.takeIf { it.startsWith("group:") }?.removePrefix("group:")
        val favorite = section.key == "favorites"
        // With one playlist its list and All channels are the same one: resting on it keeps the viewer's place.
        val samePlaylist = browsePlaylist == playlist || enabledSources().size <= 1
        if (!enter && !localOnly && !sportsVisible && !guideSearch.isVisible && samePlaylist && group == category && favoritesOnly == favorite) return
        val hadSearch = guideSearch.isVisible
        browsePlaylist = playlist; clearGuideSearch(); sportsVisible = false; localOnly = false; favoritesOnly = favorite; group = category
        Diagnostics.action("Category: ${if (favorite) "Favorites" else category ?: "All channels"}")
        focused = null; list.stopScroll(); (list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
        applyFilter(); focused = adapter.channels.firstOrNull(); focused?.let(::showInfo); updateTimes()
        if (hadSearch) showGuide(true)
        if (enter) focusChannelAt(0)
    }
    private fun openNavigation() { cancelCategoryPreview(); ++focusEpoch; pendingFocusList = null; root.bringChildToFront(navigationRail); navigationRail.focusCurrent() }
    private fun focusSidebar(remember: Boolean = true) {
        if (sportsVisible) { ++focusEpoch; navigationRail.focusCurrent(); return }
        // When moving onto a category selects it, the cursor returns to the category on screen. Returning to the
        // one it last rested on switched categories on a plain Back whenever the list had been changed another way
        // (the All channels tab, a channel picked elsewhere).
        focusCategoryAt(if (!remember) sidebarAdapter.activePosition() else if (store.guideAutoCategories) sidebarAdapter.shownPosition() else sidebarAdapter.rememberedPosition())
    }
    private fun focusCategoryAt(position: Int) {
        if (position !in 0 until sidebarAdapter.itemCount) return
        focusListRow(sidebar, position)
    }
    private fun focusListRow(target: RecyclerView, position: Int) {
        if ((::searchPanel.isInitialized && searchPanel.isVisible) || (::vodStartPanel.isInitialized && vodStartPanel.isVisible)) return
        if (pendingFocusList === target && pendingFocusEpoch == focusEpoch) return
        val row = target.findViewHolderForAdapterPosition(position)?.itemView
        if (row?.hasFocus() == true) return
        val epoch = ++focusEpoch
        if (row != null && !target.isComputingLayout) { row.requestFocus(); TvFocus.center(target, row); return }
        pendingFocusList = target; pendingFocusEpoch = epoch
        // Keep focus inside the list while an offscreen/wrapped row is attached.
        // Otherwise Android can move it to a toolbar button as the old row is recycled.
        target.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        target.isFocusableInTouchMode = true; target.requestFocus()
        target.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        target.stopScroll(); (target.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, target.height / 2 - dp(if (target === sidebar) 19 else 16))
        fun request(remaining: Int) {
            if (epoch != focusEpoch || !guideVisible || (settingsPanel?.isShown == true) || searchPanel.isVisible || vodStartPanel.isVisible) return
            val item = target.findViewHolderForAdapterPosition(position)?.itemView
            if (item != null && !target.isComputingLayout) { pendingFocusList = null; item.requestFocus(); TvFocus.center(target, item) }
            else if (remaining > 0) target.postOnAnimation { request(remaining - 1) }
            else { pendingFocusList = null; target.getChildAt(0)?.requestFocus() }
        }
        request(30)
    }

    private fun importProgress(epoch: Int, stage: String, done: Long = 0, total: Long = -1) = ui(epoch) {
        if (cachedStartup) return@ui
        loadingPanel.visibility = View.VISIBLE; loadingBar.isIndeterminate = total <= 0
        val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else null
        if (percent != null) loadingBar.progress = percent
        loadingText.text = stage + (percent?.let { " · $it%" } ?: "…")
    }

    private data class ProviderPreferences(val favorites: Set<String>, val quality: Map<String, VideoInfo>, val hidden: Map<String, Long>, val filters: GuideFilters)
    private fun receivePlaylist(selected: Source, raw: Guide, applied: (() -> Unit)? = null) {
        if (!selected.enabled || sources.none { it.id == selected.id && it.enabled }) return
        val epoch = generation; val version = (playlistVersions[selected.id] ?: 0) + 1; playlistVersions[selected.id] = version
        val before = guide; val needsMetadata = selected.id !in playlistMetadata; val previousView = providerViews[selected.id]
        imports.execute {
            val incoming = playlists.view(selected, raw)
            val scoped = if (previousView?.channels == incoming.channels) incoming.copy(channels = previousView.channels) else incoming
            val prefs = if (needsMetadata) ProviderPreferences(store.favorites(selected), store.videoInfo(selected), store.unavailable(selected).snapshot(), store.filters(selected)) else null
            val days = HashMap<String, Int>()
            scoped.channels.forEach { channel -> if (channel.catchupDays > 0) { val key = scoped.key(channel); days[key] = maxOf(days[key] ?: 0, channel.catchupDays) } }
            val at = System.currentTimeMillis()
            val merged = LinkedHashMap(before.programmes)
            scoped.programmes.forEach { (key, entries) -> merged[key] = GuideHistory.merge(before.programmes[key].orEmpty(), entries, days[key] ?: 0, at) }
            handler.post {
                if (closed || epoch != generation || playlistVersions[selected.id] != version || sources.none { it.id == selected.id && it.enabled && it.providerKey() == selected.providerKey() }) return@post
                if (prefs != null && playlistMetadata.add(selected.id)) {
                    favorites = favorites + prefs.favorites.map { playlists.key(selected.id, it) }
                    videoInfo.putAll(prefs.quality.mapKeys { playlists.key(selected.id, it.key) })
                    unavailable = UnavailableChannels((unavailable.snapshot() + prefs.hidden.mapKeys { playlists.key(selected.id, it.key) }).toMutableMap())
                    playlistFilters[selected.id] = prefs.filters
                }
                val same = providerViews[selected.id]?.channels === scoped.channels
                providerViews[selected.id] = scoped; providerOrders[selected.id] = raw.categoryOrder
                val channels = if (same) guide.channels else enabledSources().flatMap { providerViews[it.id]?.channels.orEmpty() }
                if (guide.programmes !== before.programmes) guide.programmes.forEach { (key, entries) -> if (entries !== before.programmes[key]) merged[key] = entries }
                val oldFocus = focused?.id
                guide = Guide(channels, merged, providerOrders[source?.id].orEmpty())
                if (!same) {
                    current = channels.firstOrNull { it.id == current?.id } ?: current
                    focused = channels.firstOrNull { it.id == oldFocus } ?: focused
                    val snapshot = channels; val legacy = playlists.legacySource
                    imports.execute { val prepared = GuideChannelIndex().apply { prepare(snapshot, legacy) }; handler.post { if (!closed && guide.channels === snapshot) channelIndex = prepared } }
                }
                playlistLoading.remove(selected.id); updateRefreshIndicator()
                loadingPanel.visibility = View.GONE
                if (same) { adapter.refreshRows(); updateGroups() } else { groupsForChannels = null; updateGroups(); applyFilter(); if (searchPanel.isVisible) updatePlaylistSearch() }
                resumeStartupPlayback()
                if (sportsVisible && guideVisible) scheduleSports() else (if (guideVisible) focused ?: current else current)?.let(::showInfo)
                scheduleEpg(); applied?.invoke()
                if (selected.id == source?.id) restoreAdditionalPlaylists()
            }
        }
    }
    private var readingLastViewing = false
    private var lastViewing: LastViewing? = null
    private var resumeCopies = emptyList<PlaybackCopy>()
    private var otherStartupChannel: Channel? = null
    private var startupRead: java.util.concurrent.Future<*>? = null
    private val stopWaitingForHistory = Runnable {
        if (readingLastViewing) {
            readingLastViewing = false; startupRead?.cancel(true)
            Diagnostics.action("Previous stream lookup timed out")
            resumeStartupPlayback()
        }
    }
    /** The main playlist opens first for the guide. The last channel can belong to a different,
     * deferred playlist. Read just its saved lineup now, leaving the selected main playlist alone. */
    private fun readLastViewing(main: Source) {
        val epoch = generation
        val catalog = playlists
        val servers = jellyfinServers
        val enabled = enabledSources()
        val recent = store.recentFeeds.firstOrNull()
        readingLastViewing = true
        handler.postDelayed(stopWaitingForHistory, 12_000)
        startupRead = imports.submit {
            val saved = runCatching { LastViewing.read(store) }.getOrNull()?.takeIf { record ->
                (enabled + servers).any(record::belongsTo)
            }
            val opportunity = saved?.takeIf { it.item != null }
            val copies = opportunity?.let { record ->
                val owner = (enabled + servers).first(record::belongsTo)
                runCatching { library.resumeCopies(record, owner, servers.firstOrNull(record::matchesServer)) }.getOrNull()
            }.orEmpty()
            val last = saved?.takeIf { it.channel.isNotBlank() }
            val other = enabled.firstOrNull { owner ->
                owner.id != main.id && if (last != null) owner.id == last.source else
                    recent != null && catalog.belongs(owner, recent) && catalog.key(owner.id, store.last(owner)) == recent
            }
            val channel = if (other == null || copies.isNotEmpty()) null else runCatching {
                val lineup = store.cachedLineup(other)?.channels.orEmpty()
                val chosen = last?.live(lineup) ?: lineup.firstOrNull { !it.media && catalog.key(other.id, it.id) == recent }
                chosen?.let { catalog.scope(other, it) }
            }.getOrNull()
            handler.post {
                if (closed || epoch != generation || !readingLastViewing) return@post
                handler.removeCallbacks(stopWaitingForHistory)
                readingLastViewing = false
                if (!startupPlaybackPending) return@post
                lastViewing = saved; resumeCopies = copies; otherStartupChannel = channel
                resumeStartupPlayback()
            }
        }
    }
    private fun clearLastViewing() {
        cacheWrites.execute { runCatching { store.delete(LastViewing.FILE) } }
    }
    private fun rememberTitle(ended: Boolean = false) {
        val item = onDemand?.takeIf { it.kind in setOf("movie", "episode") } ?: return
        val selected = owner(item) ?: return
        if (!firstFrame || player.currentMediaItem?.mediaId != expectedMediaId) return
        val position = versionPosition()
        val duration = player.duration
        if (ended || player.playbackState == Player.STATE_ENDED ||
            duration > 0 && duration - position <= minOf(30_000L, duration / 20)) {
            clearLastViewing(); return
        }
        val report = jellyfinReport
        val paused = demandPaused
        cacheWrites.execute { runCatching { LastViewing.title(selected, item, position, paused, report).save(store) } }
    }
    private fun resumeStartupPlayback() {
        if (!startupPlaybackPending || !started || pausedPlayback != null || current != null || onDemand != null || readingLastViewing) return
        val selected = source ?: return
        if (library.opened || settingsPanel?.opened == true || searchPanel.isVisible || vodStartPanel.isVisible || sportsVisible) return
        val previous = lastViewing
        val copy = resumeCopies.firstOrNull()
        if (previous != null && copy != null && lastInputAt == startupInputAt) {
            val owner = owner(copy.item)
            if (owner != null && previous.belongsTo(owner) && Network.allowed(copy.item.url, owner.allowHttp)) {
                library.selectCopy(copy.item, copy, resumeCopies)
                resumeCopies = emptyList(); lastViewing = null; otherStartupChannel = null
                Diagnostics.action("Reopening last watched title")
                playOnDemand(copy.item, previous.position, null, paused = previous.paused)
                library.resumeEpisodes(copy.item, owner)
                return
            }
        }
        if ((selected.id in playlistLoading || guide.channels.isEmpty()) && otherStartupChannel == null) return
        val lastLive = otherStartupChannel ?: previous?.takeIf { it.source == selected.id }?.let { record ->
            record.live(providerViews[selected.id]?.channels.orEmpty())
        }
        val recent = lastLive ?: store.recentFeeds.firstNotNullOfOrNull { id -> guide.channels.firstOrNull { it.id == id && !it.media } }
        val saved = playlists.key(selected.id, store.last(selected))
        val channel = recent ?: guide.channels.firstOrNull { it.id == saved && !it.media }
            ?: providerViews[selected.id]?.channels?.firstOrNull { !it.media } ?: guide.channels.firstOrNull { !it.media } ?: return
        val enterFullscreen = lastInputAt == startupInputAt
        startupPlaybackPending = false
        lastViewing = null; otherStartupChannel = null; resumeCopies = emptyList()
        // Only a channel from the viewer's own history counts as reopened; the lineup's first channel on a first launch does not.
        if (channel === recent || channel.id == saved) startupResumePending = channel.id
        tune(channel)
        if (enterFullscreen) showGuide(false)
    }
    /** The channel Spare reopened by itself at startup, until it shows a picture or the viewer changes channel. */
    private var startupResumeId: String? = null
    private var startupResumePending: String? = null
    /**
     * A reopened channel that has a working channel to fall back to gets 10 s rather than 15 and no second stream format:
     * on an onn 4K Pro an ended event slot never answered, and waiting out both formats left the screen black for 29 s
     * before the fallback. With nothing to fall back to, it gets the usual wait and both formats.
     */
    private fun resumeCanFallBack(): Boolean {
        val channel = current ?: return false
        return startupResumeId == channel.id && !hasPlayedChannel && onDemand == null && recentWorkingChannel(channel) != null
    }
    private fun startupTimeoutMs() = when {
        openingServer() -> (serverDeadline - android.os.SystemClock.elapsedRealtime()).coerceIn(0L, 30_000L)
        onDemand != null -> 30_000L
        resumeCanFallBack() -> 10_000L
        else -> 15_000L
    }
    /**
     * The channel Spare reopened at startup failed before showing a picture. Usually it is an event slot whose game has
     * ended ("NBA LP 03" after the game): the provider answers with no stream, and every launch greeted the viewer with an
     * error after 30 s of retries. Play the most recent channel that showed a picture instead, regular channels before
     * other event slots, and say so. Once only; a channel the viewer chose keeps the usual error and Retry.
     */
    private fun fallBackFromResume(): Boolean {
        val failed = current ?: return false
        if (startupResumeId != failed.id || hasPlayedChannel || onDemand != null || multiview.active || sportsPlaybackPlan != null) return false
        startupResumeId = null
        val next = recentWorkingChannel(failed) ?: return false
        Diagnostics.action("Startup channel had no stream · playing ${next.name}")
        tune(next)
        if (nowPlaying.isShown) nowPlaying.message("${channelLabel(failed)} has no stream right now.")
        return true
    }
    /** The most recent channel that showed a picture (saved across launches), regular channels before event slots. */
    private fun recentWorkingChannel(failed: Channel): Channel? {
        val now = System.currentTimeMillis()
        val worked = store.recentFeeds.asSequence().filter { it != failed.id }
            .mapNotNull { id -> guide.channels.firstOrNull { it.id == id && !it.media } }
            .filter { allowed(it) && !unavailable.contains(it.id, now) }.toList()
        return worked.firstOrNull { !EventChannelNames.looksLikeEvent(it.name) } ?: worked.firstOrNull()
    }
    private var additionalRestoreAsked = 0L
    private val restoreAdditionalLater = Runnable { restoreAdditionalPlaylists() }
    /**
     * Other playlists are unpacked from storage only once the startup channel has settled and the remote is idle (or after
     * [ADDITIONAL_RESTORE_MAX_WAIT_MS]). Unpacking a large one took seven seconds of processor on an onn 4K Pro and made the
     * picture stutter while Sports was opening.
     */
    private fun restoreAdditionalPlaylists() {
        handler.removeCallbacks(restoreAdditionalLater)
        if (additionalRestoreStarted || closed) return
        val others = enabledSources().filter { it.id != source?.id }
        if (others.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (additionalRestoreAsked == 0L) additionalRestoreAsked = now
        val settled = current == null || playbackWarmup.ready(playbackToken, now, started && firstFrame && player.isPlaying, player.totalBufferedDuration, 10000, 5000, 20000)
        if (now - additionalRestoreAsked < ADDITIONAL_RESTORE_MAX_WAIT_MS && (!settled || now - lastInputAt < 3000)) {
            handler.postDelayed(restoreAdditionalLater, 1000); return
        }
        additionalRestoreStarted = true; additionalRestoreAsked = 0L
        others.forEach { loadAdditionalPlaylist(it) }
    }
    private fun receiveSavedProgrammes(selected: Source, saved: Map<String, List<Programme>>, applied: () -> Unit) {
        val epoch = generation; val before = guide; val catalog = playlists
        imports.execute {
            val scoped = catalog.view(selected, Guide(emptyList(), saved)).programmes
            val days = HashMap<String, Int>()
            before.channels.forEach { channel -> val key = before.key(channel); days[key] = maxOf(days[key] ?: 0, channel.catchupDays) }
            val at = System.currentTimeMillis(); val merged = LinkedHashMap(before.programmes)
            scoped.forEach { (key, entries) ->
                // Live replies received after startup began take precedence over
                // older disk entries sharing a programme's start time.
                merged[key] = GuideHistory.merge(entries, before.programmes[key].orEmpty(), days[key] ?: 0, at)
            }
            handler.post {
                if (closed || epoch != generation || sources.none { it.id == selected.id && it.enabled && it.providerKey() == selected.providerKey() }) return@post
                if (guide.programmes !== before.programmes) guide.programmes.forEach { (key, entries) -> if (entries !== before.programmes[key]) merged[key] = entries }
                // This is an EPG-only merge: a newer lineup or the user's focus,
                // category and playback state must survive disk restoration.
                guide = guide.copy(programmes = merged)
                restoringProgrammes.remove(selected.id)
                adapter.refreshRows()
                (if (guideVisible) focused ?: current else current)?.let(::showInfo)
                if (details.isVisible) refreshDetails()
                applied()
            }
        }
    }
    private fun loadAdditionalPlaylist(selected: Source, force: Boolean = false) {
        if (!selected.enabled || selected.id == source?.id || !::playlists.isInitialized) return
        val epoch = generation; playlistLoading.add(selected.id)
        val changed = store.bindProvider(selected)
        if (changed) { playlistMetadata.remove(selected.id); library.invalidateProvider(selected.id) }
        imports.execute {
            if (changed) store.invalidateProviderFiles(selected)
            val saved = if (force) null else runCatching { store.cached(selected) }.getOrNull()
            handler.post {
                if (closed || epoch != generation || sources.none { it == selected && it.enabled }) return@post
                if (saved != null && saved.channels.isNotEmpty()) receivePlaylist(selected, saved) { refreshAdditional(selected, launch = true) }
                else refreshAdditional(selected, force = true)
            }
        }
    }
    private fun refreshAdditional(selected: Source, launch: Boolean = false, force: Boolean = false) {
        if (launch) additionalLaunch.add(selected.id)
        if (!selected.enabled || selected.id == source?.id || !started || (!force && !bulkRefreshReady()) || (!force && PlaylistRefresh.running(selected.id))) return
        val policy = store.refreshPolicy(selected); val now = System.currentTimeMillis(); val onLaunch = selected.id in additionalLaunch
        val playlist = force || !store.epgMappingReady(selected) || policy.playlistDue(store.playlistRefreshed(selected), now, onLaunch)
        val epg = !force && (!store.fullEpgAttempted(selected) || policy.epgDue(store.epgRefreshed(selected), now, onLaunch))
        additionalLaunch.remove(selected.id)
        if (!playlist && !epg) return
        val epoch = generation; ownRefreshes.add(selected)
        PlaylistRefresh.request(this, selected, playlist, epg) { result ->
            ownRefreshes.remove(selected)
            if (!closed && epoch == generation && sources.any { it == selected && it.enabled }) {
                if (result.guide != null) receivePlaylist(selected, result.guide)
                else { playlistLoading.remove(selected.id); updateRefreshIndicator(); updateGroups(); applyFilter() }
            }
        }
    }
    private fun load(selected: Source, force: Boolean = false) {
        flushVideoReadings(); cacheEpg.run()
        if (store.catalogRoot.isBlank() || sources.none { it.id == store.catalogRoot }) {
            val prefix = "playlist:${selected.id}:"
            store.recentFeeds = store.recentFeeds.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
            store.catalogRoot = selected.id
        }
        if (!::playlists.isInitialized || playlists.legacySource != store.catalogRoot) playlists = PlaylistCatalog(store.catalogRoot)
        playlists.configure(sources); providerViews.clear(); providerOrders.clear(); playlistVersions.clear(); playlistMetadata.clear(); playlistLoading.clear(); playlistFilters.clear(); playlistGroups.clear()
        playlistLoading.add(selected.id)
        browsePlaylist = selected.id
        val providerChanged = store.bindProvider(selected)
        if (providerChanged) {
            library.invalidateProvider(selected.id)
            handler.removeCallbacks(saveVideoReadings); videoSavePending = false; cancelEpgSave()
        }
        streamHealth.clear()
        clearGuideSearch()
        if (::multiview.isInitialized) multiview.close()
        if (::library.isInitialized) library.dismiss()
        saveDemandProgress(); onDemand = null; demandSubtitleMode = null; handler.removeCallbacks(demandTick); if (::demandControls.isInitialized) demandControls.visibility = View.GONE
        cachedStartup = false; deferredRefresh = null; refreshRetryAt = 0L; launchRefreshPending = false
        handler.removeCallbacks(stopWaitingForHistory); startupRead?.cancel(true)
        readingLastViewing = false; lastViewing = null; otherStartupChannel = null; resumeCopies = emptyList()
        startupPlaybackPending = true; startupInputAt = lastInputAt; additionalRestoreStarted = false; additionalRestoreAsked = 0L; handler.removeCallbacks(restoreAdditionalLater); restoringProgrammes.clear()
        stopSportsPrefetch(clear = true); clearSportsPlayback()
        val epoch = ++generation; guideTimeline.clear()
        sportsVisible = false; sportsChannels = emptyList(); selectedGame = null; sportsResults = null; watchingSports = null; replayDiscovery?.pause(); replayGames = emptyList(); sportsBackoffUntil = 0; sportsFailures = 0; sportsForcedEpg.clear()
        ++sportsEpoch; sportsComputing = false; sportsDirty = false; sportsTask?.cancel(true); handler.removeCallbacks(renderSports); sportsRenderPending = false
        if (::voiceInput.isInitialized) voiceInput.stop(); voiceSearchPending = false; handler.removeCallbacks(filterSearch); guideSearch.hideKeyboard(); guideSearch.visibility = View.GONE; guideSearch.setQuery(""); closeDetails()
        epgWanted = emptyList(); epgCheckedAt.clear(); epgDepth.clear(); epgErrors.clear(); handler.removeCallbacks(fetchVisibleEpg); cancelEpgSave()
        epgBackgroundFor = null; epgBackgroundOrdering = null; epgBackgroundRequests = 0; epgBackgroundFailures = 0; epgBackgroundNotBefore = android.os.SystemClock.elapsedRealtime() + 45000; handler.removeCallbacks(fetchBackgroundEpg)
        pendingEpg.clear(); handler.removeCallbacks(applyEpgUpdates); epgApplyScheduled = false
        importTask?.cancel(true)
        firstFrame = false; expectedMediaId = ""; playbackUrl = ""
        cancelPlaybackCallbacks(); playbackToken++; player.stop(); frameRates.clear(); current = null; playbackLoading.visibility = View.GONE; retryPanel.visibility = View.GONE; failedBehindPage = false
        playlistSearch.pause(cancel = true)
        source = selected; focused = null; store.active = selected.id; favorites = emptySet()
        filters = store.filters(selected); sportsFilters = store.sportsFilters(selected).copy(minHeight = 0); videoInfo = mutableMapOf(); unavailable = UnavailableChannels(); unavailable.prune(System.currentTimeMillis()); workingUrls.clear(); lastWorkingChannel = null
        group = null; query = ""; favoritesOnly = false; guide = Guide.EMPTY; updateGroups(); applyFilter()
        // A playlist already saved on this TV is read from storage, not downloaded again; say so.
        val savedBefore = !force && store.playlistRefreshed(selected) > 0
        status.text = if (savedBefore) "Opening ${selected.name} from this TV…" else "Loading ${selected.name}…"
        importProgress(epoch, if (savedBefore) "Opening your saved playlist" else "Opening playlist"); showGuide(true)
        val began = Timings.now()
        importTask = imports.submit {
            if (providerChanged) store.invalidateProviderFiles(selected)
            val saved = if (force) null else runCatching { store.cachedLineup(selected) }.getOrNull()
            if (saved != null && saved.channels.isNotEmpty()) {
                ui(epoch) {
                    restoringProgrammes.add(selected.id)
                    // Apply the playable lineup before reading its larger EPG. A
                    // second receive must not invalidate this fast first apply.
                    receivePlaylist(selected, saved) {
                        Timings.since("Channels", began)
                        cachedStartup = true
                        status.text = "Loading saved programme guide…"
                        imports.execute {
                            val programmes = runCatching { store.cachedProgrammes(selected) }.getOrDefault(emptyMap())
                            val savedReplays = runCatching { SportsReplayHistory.decode(store.read("sports-replays-${selected.id}.enc"), saved, System.currentTimeMillis()) }.getOrDefault(emptyMap())
                            ui(epoch) {
                                savedReplays.forEach { (game, choices) -> replayCache["${selected.id}:$epoch:$game"] = System.currentTimeMillis() to choices }
                                receiveSavedProgrammes(selected, programmes) {
                                    Timings.since("Saved guide", began)
                                    status.text = store.refreshError(selected).takeIf { it.isNotBlank() && !RefreshPolicy.onlyGuideLink(it) }?.let { "Using saved guide · $it" }.orEmpty()
                                    scheduleEpg(); autoRefresh(selected, true)
                                }
                            }
                        }
                    }
                }
            } else ui(epoch) {
                refreshCurrent(selected, true, false) {
                    if (selected.kind != "xtream" || selected.epgUrl.isNotBlank()) refreshCurrent(selected, false, true) else autoRefresh(selected, true)
                }
            }
        }
    }
    private fun autoRefresh(selected: Source, launch: Boolean) {
        launchRefreshPending = launchRefreshPending || launch
        if (!started || guide.channels.isEmpty() || selected.id in restoringProgrammes || !bulkRefreshReady()) return
        val refreshLaunch = launchRefreshPending; launchRefreshPending = false
        val policy = store.refreshPolicy(selected); val now = System.currentTimeMillis()
        val playlist = !store.archiveMetadataReady(selected) || !store.epgMappingReady(selected) || policy.playlistDue(store.playlistRefreshed(selected), now, refreshLaunch)
        val epg = !store.fullEpgAttempted(selected) || policy.epgDue(store.epgRefreshed(selected), now, refreshLaunch)
        if ((playlist || epg) && !PlaylistRefresh.running(selected.id)) refreshCurrent(selected, playlist, epg)
    }
    private fun refreshCurrent(selected: Source, playlist: Boolean = true, epg: Boolean = true, after: (() -> Unit)? = null) {
        val epoch = generation
        ownRefreshes.add(selected); updateRefreshIndicator()
        PlaylistRefresh.request(this, selected, playlist, epg) { result ->
            ownRefreshes.remove(selected)
            if (closed || epoch != generation) return@request
            if (source != selected) {
                // Update now on another enabled playlist: show its new channels and categories straight away, as a
                // scheduled refresh does, instead of only after Spare restarts.
                if (started && sources.any { it == selected && it.enabled }) result.guide?.let { receivePlaylist(selected, it) }
                return@request
            }
            // A successful download is not yet a visible lineup: receivePlaylist
            // still scopes/indexes it off-thread before dismissing startup progress.
            if (result.guide == null) { playlistLoading.remove(selected.id); updateRefreshIndicator(); loadingPanel.visibility = View.GONE; restoreAdditionalPlaylists() }
            if (!started) { deferredRefresh = result; if (result.error.isBlank()) after?.invoke(); return@request }
            if (result.guide != null) mergeRefresh(result, if (result.error.isBlank()) after else null)
            // A refused extra guide link alone is not news on the guide: the channels and the provider's guide updated.
            status.text = if (result.error.isBlank() || RefreshPolicy.onlyGuideLink(result.error)) "" else "Using saved guide · ${result.error}"
            refreshRetryAt = System.currentTimeMillis() + if (result.error.isBlank()) 30000 else 15 * 60000
            if (result.guide == null && guide.channels.isEmpty()) notice("Could not load playlist", result.error.ifBlank { "Check playlist settings and Retry." })
        }
    }
    private fun mergeRefresh(result: PlaylistRefresh.Result, applied: (() -> Unit)? = null) {
        val selected = source ?: return
        result.guide?.let { receivePlaylist(selected, it, applied = applied) }
    }
    private fun ui(epoch: Int, task: () -> Unit) { handler.post { if (!closed && epoch == generation) task() } }
    private fun tune(channel: Channel) = tune(channel, null)
    private fun tune(channel: Channel, trace: SportsClickTrace?) {
        startupResumeId = startupResumePending?.takeIf { it == channel.id }; startupResumePending = null
        // A playlist added during first-run setup loads in the background; its first channel waits until setup ends.
        if (onboarding?.opened == true) { onboardingTune = channel; return }
        Diagnostics.action("Channel: ${channel.name}")
        clearSleepEnded()
        startupPlaybackPending = false
        watchingRedZone = false; redZoneAutoPending = false
        scoreStripLoading = null; if (::scoreStrip.isInitialized) scoreStrip.tuning(null)
        watchingSports = watchingSports?.takeIf { result -> result.channels.any { it.id == channel.id && it.url == channel.url } }
        sportsReplayGame = null; startOver = null; startOverStreams = null; startOverTask?.cancel(true); startOverTask = null; startOverSeek = null; handler.removeCallbacks(applyStartOverSeek)
        stopSportsPrefetch(); stopSportsBackground(); ++sportsMatchEpoch; sportsMatchTask?.cancel(true); sportsMatchTask = null
        clearSportsPlayback()
        val selected = owner(channel) ?: return
        if (!selected.enabled || !Network.allowed(channel.url, selected.allowHttp)) { toast("This channel needs an enabled playlist with HTTP or HTTPS playback allowed."); return }
        performanceOverlay?.sports?.tune(trace, channel.id)
        performanceOverlay?.tune()
        saveDemandProgress(); onDemand = null; demandSubtitleMode = null; demandControls.visibility = View.GONE; handler.removeCallbacks(demandTick); handler.removeCallbacks(hideDemandControls)
        closeDetails(); cancelPlaybackCallbacks(); playbackToken++
        hasPlayedChannel = false; playbackRebuffers = 0; playbackReconnects = 0; playbackLoadErrors = 0
        startupFailures = StartupFailures(); reconnects = ReconnectBudget(); firstFrame = false; alternateUsed = false; lastVideoInfo = null; hideRetryPanel()
        current = channel; previewCaption.text = "Full screen · ${channel.name}"; showInfo(channel)
        playbackUrl = if (selected.kind == "xtream") when (store.streamFormat(selected)) { "ts" -> StreamUrls.format(channel.url, "ts") ?: channel.url; "hls" -> StreamUrls.format(channel.url, "m3u8") ?: channel.url; else -> channel.url } else channel.url
        if (selected.kind == "xtream" && store.streamFormat(selected) == "auto") playbackUrl = workingUrls[channel.id] ?: playbackUrl
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverrides().build()
        applyCaptionPreference()
        if (started) { saveDemandProgress(); playAttempt() }
        if (!guideVisible) showNowPlaying()
        scheduleEpg()
    }
    private fun playingHls() = jellyfinReport?.manifestMimeType?.let { it == MimeTypes.APPLICATION_M3U8 }
        ?: playbackUrl.substringBefore('?').endsWith(".m3u8", true)

    private fun playAttempt(phase: PlaybackPhase = PlaybackPhase.OPENING) {
        if (playbackUrl.isBlank() || pausedPlayback != null) return
        cancelPlaybackCallbacks(); failedBehindPage = false
        if (details.isVisible) details.message("")
        if (nowPlaying.isVisible) nowPlaying.message("")
        performanceOverlay?.attempt()
        playbackToken++; playbackDroppedFrames = 0; expectedMediaId = "${onDemand?.id ?: current?.id}:$playbackToken"
        // Movies are measured too: a 4K title that arrives more slowly than it plays stalls every few seconds.
        handler.removeCallbacks(confirmPlayback); stableVersionUrl = null
        lastVersionIssue = ""; lastDropAt = 0L
        Traffic.streamStarted(Traffic.now())
        performanceOverlay?.sports?.playing?.attempt(expectedMediaId)
        firstFrame = false; lastVideoInfo = null; measuredFrameRate = 0f; decoderFrameRate = 0f; scanEvidence = "unknown"; audioRoute = ""; audioDecoderName = ""; unplayableAudio = ""; captionSawCue = false; captionScanCount = 0; cancelCaptionProbe(); showPlaybackLoading(phase)
        val itemBuilder = MediaItem.Builder().setUri(playbackUrl.toUri()).setMediaId(expectedMediaId)
        val manifest = jellyfinReport?.manifestMimeType
        if (manifest != null) itemBuilder.setMimeType(manifest)
        if (onDemand?.kind in setOf("movie", "episode")) itemBuilder.setTag(PlaybackLoadControl.VOD)
        if (onDemand == null) itemBuilder.setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build())
        val item = itemBuilder.build()
        val media = if (playingHls()) {
            HlsMediaSource.Factory(providerFactory).setAllowChunklessPreparation(!captionsEnabled()).setLoadErrorHandlingPolicy(ProviderLoadErrors(liveHlsEndpoint = playbackUrl.takeIf { onDemand == null }, demand = { onDemand != null }, demandPlaying = { onDemand != null && firstFrame })).setExtractorFactory(CaptionHlsExtractors(tsFlags)).createMediaSource(item)
        } else mediaFactory.createMediaSource(item)
        // Zapping keeps the last channel's picture until the next one draws. A title opening shows black instead: the old
        // channel's picture under a title's controls looked like the title had not started.
        video.setKeepContentOnPlayerReset(onDemand == null)
        if (onDemand == null) player.setMediaSource(media) else player.setMediaSource(media, demandPosition.coerceAtLeast(0))
        if (!multiview.active) frameRates.begin(if (onDemand == null) videoInfo[current?.id]?.fps ?: 0f else 0f)
        applyTunneling()
        journal(PlaybackJournal.Event.OPEN)
        player.prepare(); player.playWhenReady = onDemand == null || !demandPaused
        if (openingServer() && !serverRetried) handler.postDelayed(serverFirstBytesTimeout, 10_000L)
        handler.postDelayed(startupTimeout, startupTimeoutMs())
    }
    private fun tryAlternate(): Boolean {
        val selected = playbackSource() ?: return false
        if (onDemand != null || hasPlayedChannel || selected.kind != "xtream" || store.streamFormat(selected) != "auto" || alternateUsed) return false
        val alternate = StreamUrls.alternate(playbackUrl) ?: return false
        performanceOverlay?.sports?.playing?.outcome("trying alternate format")
        alternateUsed = true; playbackUrl = alternate; playAttempt(PlaybackPhase.ALTERNATE)
        return true
    }
    private fun showPlaybackFailure(detail: String, providerRange: Boolean = false) {
        if (fallBackFromResume()) return
        val trace = performanceOverlay?.sports?.playing
        trace?.outcome("failed")
        journal(PlaybackJournal.Event.FAILED)
        if (onDemand == null && !multiview.active) current?.let { streamHealth.problem(it.id, android.os.SystemClock.elapsedRealtime(), true) }
        val plan = sportsPlaybackPlan
        if (plan != null && !plan.accepted && plan.channel?.id == current?.id) {
            if (playNextSportsCandidate("Stream failed · trying another match")) return
            trace?.finish("candidates exhausted")
            cancelPlaybackCallbacks(); player.stop(); showSportsAlternatives("The automatic attempts could not open this game. Choose another stream. $detail"); return
        }
        trace?.finish("playback failed")
        pendingSportsTune = null; if (::sportsPanel.isInitialized) sportsPanel.finishTuning()
        cancelPlaybackCallbacks()
        saveDemandProgress(); player.stop(); playbackLoading.visibility = View.GONE; playbackError.text = detail
        retryPanel.findViewWithTag<View>("playback-retry-versions").isVisible = onDemand?.kind in setOf("movie", "episode")
        retryPanel.findViewWithTag<View>("playback-retry-start").isVisible = providerRange && demandPosition > 0
        retryPanel.findViewWithTag<View>("playback-retry-library").isVisible = providerRange
        retryPanel.findViewWithTag<View>("sports-other-streams")?.isVisible = playbackGame() != null || plan != null
        if (pageInFront()) {
            // Behind a page: the page keeps the remote and the preview says the channel is unavailable. Full screen shows the
            // error with Retry (see [syncFailure]); a stream that starts in the meantime clears it.
            failedBehindPage = true; retryPanel.visibility = View.GONE; if (guideVisible) previewCaption.text = unavailableCaption()
            return
        }
        if (!retryPanel.isVisible) retryReturnFocus = currentFocus?.takeUnless { it.within(retryPanel) }
        retryPanel.visibility = View.VISIBLE; root.bringChildToFront(retryPanel)
        focusRetry()
    }
    private fun focusRetry() { (retryPanel.getChildAt(1) as ViewGroup).getChildAt(0).requestFocus() }
    /** Anything the viewer opened over the picture, which keeps the remote. */
    private fun pageInFront() = guideVisible || library.opened || settingsPanel?.opened == true || sportsCalendar?.opened == true || searchPanel.isVisible ||
        vodStartPanel.isVisible || gameWatchPanel.isVisible || details.isVisible || onboarding?.opened == true || scoreStrip.isVisible && scoreStrip.interactive
    /**
     * The error belongs to full screen. Whichever way a page opens or closes, it never stays over a page (where the remote
     * cannot reach it) and comes back, with the remote on Retry, when the page is gone.
     */
    private fun syncFailure() {
        if (closed || !::library.isInitialized || !::gameWatchPanel.isInitialized || !::scoreStrip.isInitialized) return
        if (retryPanel.isVisible && pageInFront()) { retryPanel.visibility = View.GONE; failedBehindPage = true; retryReturnFocus = null }
        else if (failedBehindPage && !retryPanel.isVisible && !pageInFront()) { handler.removeCallbacks(presentFailure); handler.post(presentFailure) }
    }
    private val presentFailure = Runnable { if (!closed && !pageInFront()) presentFailureBehindPage() }
    private fun unavailableCaption() = "Unavailable · ${current?.name ?: onDemand?.title.orEmpty()}"
    /** Full screen after a stream failed behind a page: the error it held back, with the remote on Retry. */
    private fun presentFailureBehindPage() {
        if (!failedBehindPage) return
        failedBehindPage = false
        if (current == null && onDemand == null) return
        if (multiview.active) return
        retryReturnFocus = null; retryPanel.visibility = View.VISIBLE; root.bringChildToFront(retryPanel)
        focusRetry()
    }
    /** Closes the error panel. If the remote was on it, the remote goes back to where it was before the error, never to the menu handle. */
    private fun hideRetryPanel() {
        failedBehindPage = false
        val held = retryPanel.isVisible && retryPanel.hasFocus()
        retryPanel.visibility = View.GONE
        val back = retryReturnFocus; retryReturnFocus = null
        if (!held) return
        // Guide rows and Sports cards are rebuilt while the error shows, so those return to the viewer's channel or card instead of an old row.
        val row = back != null && (back.within(list) || ::sportsPanel.isInitialized && back.within(sportsPanel))
        if (back != null && !row && back.isAttachedToWindow && back.isShown && back.requestFocus()) return
        if (guideVisible) focusChannel() else { root.isFocusableInTouchMode = true; root.requestFocus() }
    }
    private fun View.within(parent: View): Boolean {
        var view: View? = this
        while (view != null) { if (view === parent) return true; view = view.parent as? View }
        return false
    }
    private fun cancelPlaybackCallbacks() {
        handler.removeCallbacks(serverFirstBytesTimeout)
        handler.removeCallbacks(retry); handler.removeCallbacks(startupTimeout); handler.removeCallbacks(revealBuffering)
        handler.removeCallbacks(monitorPlayback); monitoringPlayback = false; playbackProgress.reset(); debugVideoOutput?.pause()
    }
    private fun ownsPlayback() = !closed && started && pausedPlayback == null && (current != null || onDemand != null) &&
        player.currentMediaItem?.mediaId == expectedMediaId
    private fun syncPlaybackMonitoring() {
        if (!::player.isInitialized) return
        handler.removeCallbacks(revealBuffering)
        val active = started && pausedPlayback == null && player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        if (active && firstFrame && hasPlayedChannel && player.playbackState == Player.STATE_BUFFERING) {
            handler.postDelayed(revealBuffering, 750)
        } else if (player.playbackState == Player.STATE_READY && firstFrame) playbackLoading.visibility = View.GONE
        if (ownsPlayback()) {
            if (!monitoringPlayback) { monitoringPlayback = true; handler.post(monitorPlayback) }
        } else { handler.removeCallbacks(monitorPlayback); monitoringPlayback = false; playbackProgress.reset() }
    }
    private fun showPlaybackLoading(phase: PlaybackPhase) {
        playbackPhase = phase; playbackLoading.contentDescription = phase.label
        positionPlaybackLoading()
        playbackLoading.visibility = View.VISIBLE
    }
    private fun positionPlaybackLoading() {
        val preview = guideVisible && store.smallPreview
        playbackLoading.layoutParams = if (preview) FrameLayout.LayoutParams(dp(320), dp(3), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(175) + if (guideSearch.isVisible) dp(60) else 0; marginEnd = dp(18)
        } else FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM)
    }
    private var serverRetried = false
    private var serverDeadline = 0L
    private fun openingServer() = !hasPlayedChannel && onDemand?.let { Jellyfin.native(it.id) != null } == true
    private fun resetTitleStartup() {
        playbackRebuffers = 0
        playbackReconnects = 0
        playbackLoadErrors = 0
        serverRetried = false
        // All versions share this budget. A long version list must never multiply the wait by its size.
        serverDeadline = android.os.SystemClock.elapsedRealtime() + 60_000L
    }
    /**
     * A media server's link can fail once while the service behind it finds the file (a debrid resolver answered 404 and
     * then redirected to the file a moment later): it is asked for once more. If it fails again, or another copy of the
     * title is waiting, the next one plays from the same point: the server's other versions, then the playlists' copies.
     * A stream that was already playing and drops without an HTTP error reconnects as usual instead.
     */
    private fun serverCopyFailed(status: Int?): Boolean {
        val item = onDemand ?: return false
        if (firstFrame && status == null) return false
        if (openingServer() && android.os.SystemClock.elapsedRealtime() >= serverDeadline) {
            showPlaybackFailure("This title took too long to open. Choose Retry or go back to Versions. (STREAM_TIMEOUT)")
            return true
        }
        if (Jellyfin.native(item.id) != null && !serverRetried) {
            serverRetried = true
            Destinations.forget(item.url)
            Diagnostics.action("Server version failed${status?.let { " (HTTP $it)" }.orEmpty()} · asking once more")
            cancelPlaybackCallbacks()
            playbackReconnects++
            journal(PlaybackJournal.Event.RECONNECT)
            saveDemandProgress()
            player.stop()
            showPlaybackLoading(PlaybackPhase.RECONNECTING)
            handler.postDelayed(retry, if (status == null) 250L else 1500L)
            return true
        }
        val next = library.fallbackFor(item)
        if (next == null) {
            if (!openingServer()) return false
            showPlaybackFailure("This version could not start. Choose Retry or go back to Versions." +
                status?.let { " (HTTP $it)" }.orEmpty())
            return true
        }
        journal(PlaybackJournal.Event.FAILOVER)
        Diagnostics.action("Copy failed${status?.let { " (HTTP $it)" }.orEmpty()} · trying the next one")
        toast("That version would not play · trying the next one")
        saveDemandProgress()
        playOnDemand(next, demandPosition, null, fallback = !hasPlayedChannel)
        return true
    }
    /** Where an on-demand title is playing from, for the player's controls: the server and its version, or the playlist. */
    private fun demandSource(item: OnDemand, video: String): String {
        if (item.kind !in setOf("movie", "episode")) return video
        // A playlist's copy of a server title also reports to the server, but it plays from the playlist.
        val server = Jellyfin.report(item.url)?.server?.takeIf { Jellyfin.native(item.id) != null }
        if (server != null) return listOf("From ${server.name}", Jellyfin.label(item.url)).filter(String::isNotBlank).joinToString(" · ")
        val playlist = owner(item)?.name
        val format = video.removeSuffix(" · FPS unavailable").removeSuffix("FPS unavailable").trim()
        return listOfNotNull(playlist?.let { "From $it" }, format.ifBlank { MovieVersions.label(item.title).text }).joinToString(" · ")
    }
    private fun reconnectOrFail(detail: String) {
        journal(PlaybackJournal.Event.RECONNECT)
        if (onDemand == null && !multiview.active) current?.let { streamHealth.problem(it.id, android.os.SystemClock.elapsedRealtime(), true) }
        cancelPlaybackCallbacks()
        if (!reconnects.take(android.os.SystemClock.elapsedRealtime())) { showPlaybackFailure(detail); return }
        playbackReconnects++
        saveDemandProgress(); if (resumeStartOverOnRetry()) return
        player.stop(); showPlaybackLoading(PlaybackPhase.RECONNECTING); handler.postDelayed(retry, 1500)
    }
    private fun saveUnavailable() {
        // Cards keep what they found: a hidden channel returning after 15 minutes cleared every card's result, so after an hour
        // of RedZone each card searched again. Sports relabels its cards from the saved results with the new hidden set.
        if (sportsVisible && guideVisible && ::sportsPanel.isInitialized) queueSportsPrefetch()
        val hidden = unavailable.snapshot(); val owners = sources.toList()
        if (::playlists.isInitialized) cacheWrites.execute { owners.forEach { selected -> store.saveUnavailable(selected, UnavailableChannels(hidden.filterKeys { playlists.belongs(selected, it) }.mapKeys { playlists.rawKey(selected.id, it.key) }.toMutableMap())) } }
    }
    private fun hideUnavailable() {
        val failed = current ?: return
        // Right after launch nothing has played yet this session: use the saved recent channels.
        val fallback = lastWorkingChannel ?: if (startupResumeId == failed.id) recentWorkingChannel(failed) else null
        startupResumeId = null
        val trace = performanceOverlay?.sports?.playing
        trace?.outcome("unavailable")
        unavailable.hide(failed.id, System.currentTimeMillis()); saveUnavailable()
        if (sportsPlaybackPlan?.channel?.id == failed.id) {
            if (playNextSportsCandidate("Stream unavailable · trying another match")) return
            trace?.finish("candidates exhausted")
            cancelPlaybackCallbacks(); player.stop(); showSportsAlternatives("Those game streams are unavailable. Choose another result."); return
        }
        trace?.finish("stream unavailable")
        cancelPlaybackCallbacks(); expectedMediaId = ""; firstFrame = false; player.stop(); playbackLoading.visibility = View.GONE; retryPanel.visibility = View.GONE; failedBehindPage = false
        current = null; applyFilter(); showGuide(true)
        status.text = "${failed.name} is unavailable · hidden for 15 minutes. Retry in Settings."
        toast("Channel unavailable · hidden temporarily")
        fallback?.takeIf { it.id != failed.id && guide.channels.any { next -> next.id == it.id } && !unavailable.contains(it.id, System.currentTimeMillis()) }?.let { tune(it) }
    }
    private fun recordVideo(info: VideoInfo) {
        if (onDemand != null) { lastVideoInfo = info; return }
        if (source == null) return
        val channel = current ?: return
        val previous = videoInfo[channel.id]
        val observed = info.retainingKnownRate(previous)
        lastVideoInfo = observed
        if (previous == observed) return
        videoInfo[channel.id] = observed
        // Coverage is independent of measured quality; cached matches are ranked using fresh readings.
        if (SportsStreams.preferenceRank(channel, previous, sportsFilters) != SportsStreams.preferenceRank(channel, observed, sportsFilters) || FrameRateFilter.bucket(previous?.fps ?: 0f) != FrameRateFilter.bucket(observed.fps) || channel.quality(previous)?.height != channel.quality(observed)?.height) {
            // Keep the discovered channel visible while its quality label is refreshed off-thread.
            if (guideVisible && sportsVisible && !sportsPanel.watching) queueSportsPrefetch()
        }
        if (::sportsPanel.isInitialized) sportsPanel.refreshStreamLabels()
        if (!videoSavePending) { videoSavePending = true; handler.postDelayed(saveVideoReadings, 5000) }
        adapter.refreshRows()
        if (!guideVisible || focused?.id == channel.id) showInfo(channel); if (details.isVisible) refreshDetails()
    }
    private fun scheduleEpg() { handler.removeCallbacks(fetchVisibleEpg); handler.postDelayed(fetchVisibleEpg, 250) }
    private fun collectVisibleEpg() {
        val browsing = library.browsingHistory
        if (!started || library.opened && !browsing || onDemand != null || multiview.active || enabledSources().none { it.kind == "xtream" }) return
        if (browsing) { library.historyAhead().let { (channels, seen) -> epgWanted = channels; epgUrgent = seen }; pumpEpg(); return }
        if (!guideVisible || sportsVisible || searchPanel.isVisible) { pumpEpg(); return }
        val channels = adapter.channels
        val layout = list.layoutManager as LinearLayoutManager
        val first = if (guideVisible) layout.findFirstVisibleItemPosition().coerceAtLeast(0) else channels.indexOfFirst { it.id == current?.id }.coerceAtLeast(0)
        val last = if (guideVisible) layout.findLastVisibleItemPosition().coerceAtLeast(first) else first
        val visible = channels.subList(first.coerceAtMost(channels.size), minOf(last + 1, first + 20, channels.size))
        val urgent = (listOfNotNull(current, focused) + visible).distinctBy { it.id }
        // Read ahead in the scroll direction, then a little behind, then the rest of this
        // category, so rows are filled before the remote reaches them.
        val below = channels.subList(minOf(last + 1, channels.size), minOf(last + 61, channels.size))
        val above = channels.subList(maxOf(0, first - 20), first.coerceAtMost(channels.size)).asReversed()
        val ahead = if (epgScrollDown) below + above else above + below
        val rest = if (channels.size <= EPG_READ_AHEAD_LIMIT) channels else emptyList()
        epgWanted = (urgent + ahead + rest).distinctBy { it.id }.take(EPG_READ_AHEAD_LIMIT)
        epgUrgent = urgent.size
        pumpEpg()
    }
    private fun pumpEpg() {
        val browsing = library.browsingHistory
        if (closed || !started || library.opened && !browsing || onDemand != null || multiview.active) return
        val epoch = generation; val now = System.currentTimeMillis()
        if (sportsVisible && guideVisible && now < sportsBackoffUntil) return
        // Re-evaluate the visible screen after each completed request. A previous guide view must not keep filling rows behind another screen.
        val readingGuide = guideVisible && !sportsVisible && !searchPanel.isVisible
        val wanted = when {
            readingGuide || browsing -> epgWanted
            guideVisible && sportsVisible && sportsPanel.watching -> (listOfNotNull(current) + sportsChannels).distinctBy(guide::key).take(5)
            else -> listOfNotNull(current)
        }
        val urgent = if (readingGuide || browsing) epgUrgent else wanted.size
        fun depth(channel: Channel) = if (sportsVisible && guideVisible) 4 else if (guideVisible && guideTimeline.ahead(channel.id)) 72 else 24
        fun needs(channel: Channel): Boolean {
            val selected = owner(channel) ?: return false
            if (selected.id in restoringProgrammes) return false
            if (!providerEpgFor(selected, channel, now)) return false
            val target = if (sportsVisible && guideVisible || browsing) now else maxOf(now, guideTimeline.start(channel.id)) + 30 * 60000L
            val missing = guide.at(channel, now) == null || (!(sportsVisible && guideVisible) && (guide.programmes[guide.key(channel)].orEmpty().maxOfOrNull { it.end } ?: 0) < target)
            return (channel.id in sportsForcedEpg || missing) && (now - (epgCheckedAt[channel.id] ?: 0) >= 5 * 60000L || depth(channel) > (epgDepth[channel.id] ?: 0))
        }
        while (epgActive < 3) {
            val readAhead = now >= epgAheadPausedUntil
            val candidates = if (readAhead) wanted else wanted.take(urgent.coerceAtLeast(1))
            val index = candidates.indexOfFirst { "$epoch:${it.id}" !in epgInFlight && needs(it) }
            if (index < 0) {
                if (readingGuide) warmGuideInBackground(epoch, now)
                return
            }
            // Keep one worker free for rows the viewer can see right now.
            if (index >= urgent && epgActive >= 2) return
            val channel = candidates[index]
            val selected = owner(channel) ?: return
            startEpgRequest(channel, selected, depth(channel), epoch, now, background = false)
        }
    }
    /**
     * Fill the whole guide quietly, one request at a time and only when nothing visible is
     * waiting, so a category opened later already has programmes (and they are saved for the
     * next launch). Providers whose XMLTV download works never need this: their channels are
     * already filled, so these checks skip them.
     */
    private fun warmGuideInBackground(epoch: Int, now: Long) {
        if (epgActive > 0 || now < epgAheadPausedUntil || epgBackgroundRequests >= EPG_BACKGROUND_LIMIT) return
        // A game being matched to channels gets the provider to itself.
        if (sportsMatchTask?.isDone == false || sportsWarmActive.isNotEmpty()) { handler.removeCallbacks(fetchBackgroundEpg); handler.postDelayed(fetchBackgroundEpg, 5000); return }
        // Let startup playback and the first visible rows settle before quiet background work.
        val wait = maxOf(epgBackgroundNotBefore, lastInputAt + 5000) - android.os.SystemClock.elapsedRealtime()
        if (wait > 0) { handler.removeCallbacks(fetchBackgroundEpg); handler.postDelayed(fetchBackgroundEpg, wait); return }
        if (epgBackgroundFor !== guide.channels) {
            // Ranking thousands of channels is CPU work: build the order off the UI thread.
            val channels = guide.channels
            if (epgBackgroundOrdering === channels) return
            epgBackgroundOrdering = channels
            val favoriteIds = favorites; val followed = store.followedTeams; val networks = sportsNetworks()
            epgOrderNetworks = networks
            epgOrderWorker.execute {
                // Favorites, then likely game networks (so Sports matches from the saved guide instead of
                // asking the provider per game), then everything else in guide order.
                val all = channels.filter { !it.media }
                val sports = runCatching { SportsGuide.warmChannels(all, favoriteIds, followed, networks) }.getOrDefault(emptyList())
                val order = (all.filter { it.id in favoriteIds } + sports + all).distinctBy { it.id }
                handler.post {
                    if (!closed && epgBackgroundOrdering === channels) {
                        epgBackgroundOrdering = null
                        if (guide.channels === channels) { epgBackgroundFor = channels; epgBackgroundOrder = order; epgBackgroundCursor = 0; pumpEpg() }
                    }
                }
            }
            return
        }
        val order = epgBackgroundOrder
        while (epgBackgroundCursor < order.size) {
            val channel = order[epgBackgroundCursor++]
            val selected = owner(channel) ?: continue
            if (!selected.enabled || !providerEpgFor(selected, channel, now) || selected.id in restoringProgrammes) continue
            // A running full-guide refresh will fill these channels itself.
            if (PlaylistRefresh.running(selected.id)) { handler.removeCallbacks(fetchBackgroundEpg); handler.postDelayed(fetchBackgroundEpg, 15000); epgBackgroundCursor--; return }
            if (unavailable.contains(channel.id, now) || "$epoch:${channel.id}" in epgInFlight) continue
            val key = guide.key(channel)
            val ends = guide.programmes[key].orEmpty().maxOfOrNull { it.end } ?: 0
            if (guide.at(channel, now) != null && ends >= now + 3 * 3600000L) continue
            if (now - (epgCheckedAt[channel.id] ?: 0) < 30 * 60000L) continue
            epgBackgroundRequests++
            startEpgRequest(channel, selected, 24, epoch, now, background = true)
            return
        }
    }
    /**
     * An Xtream channel's own guide, asked one channel at a time. A guide link replaces it only where the link has programmes
     * ahead: a channel the link lacks still shows the provider's guide.
     */
    private fun providerEpgFor(source: Source, channel: Channel, now: Long, within: Guide = guide) = source.kind == "xtream" &&
        (source.epgUrl.isBlank() || within.programmes[within.key(channel)].orEmpty().none { it.end > now })
    private fun startEpgRequest(channel: Channel, selected: Source, requestedDepth: Int, epoch: Int, now: Long, background: Boolean) {
        val request = "$epoch:${channel.id}"; epgInFlight.add(request); epgCheckedAt[channel.id] = now; epgDepth[channel.id] = requestedDepth; sportsForcedEpg.remove(channel.id); epgActive++
        epgWorkers.execute {
            val result = runCatching { XtreamEpg.load(selected, channel, requestedDepth) }
            handler.post {
                epgActive--; epgInFlight.remove(request)
                if (!closed && epoch == generation) {
                    if (background) {
                        // Quiet work never shows errors; repeated failures pause it instead of retrying the provider.
                        if (result.isSuccess) epgBackgroundFailures = 0
                        else if (++epgBackgroundFailures >= 5) { epgBackgroundFailures = 0; epgBackgroundNotBefore = android.os.SystemClock.elapsedRealtime() + 10 * 60000L }
                        if ((result.exceptionOrNull() as? HttpFailure)?.status in setOf(401, 403, 429, 503)) epgAheadPausedUntil = System.currentTimeMillis() + 10 * 60000L
                        result.getOrNull()?.takeIf { it.isNotEmpty() && owner(channel)?.enabled == true }?.let { entries -> pendingEpg[channel.id] = EpgUpdate(channel, entries, now, background = true); scheduleEpgApply(2500) }
                    } else result.onSuccess { entries ->
                        sportsFailures = 0
                        if (entries.isNotEmpty()) {
                            if (owner(channel)?.enabled == true) { pendingEpg[channel.id] = EpgUpdate(channel, entries, now); scheduleEpgApply() }
                            epgErrors.remove(channel.id)
                        } else epgErrors[channel.id] = "Provider supplied no current programme data."
                    }.onFailure { failure ->
                        epgErrors[channel.id] = "Guide unavailable · ${SourceErrors.message(failure)}"
                        // A busy or rate-limiting provider pauses read-ahead, never the visible rows.
                        if ((failure as? HttpFailure)?.status in setOf(403, 429, 503)) epgAheadPausedUntil = System.currentTimeMillis() + 2 * 60000L
                        if (sportsVisible && guideVisible) {
                            sportsFailures++
                            if ((failure as? HttpFailure)?.status in setOf(401, 403, 429) || sportsFailures >= 3) sportsBackoffUntil = System.currentTimeMillis() + 5 * 60000L
                        }
                    }
                    if (!background && (result.isFailure || result.getOrNull().isNullOrEmpty())) {
                        if (guideVisible) adapter.refreshRows()
                        (if (guideVisible) focused ?: current else current)?.let(::showInfo)
                    }
                }
                if (!closed) { if (background) handler.postDelayed(fetchBackgroundEpg, EPG_BACKGROUND_GAP_MS) else pumpEpg() }
            }
        }
    }
    private fun showInfo(channel: Channel) {
        if (sportsVisible && guideVisible && selectedGame != null) { showGameInfo(selectedGame!!); return }
        val programme = guide.at(channel, if (guideVisible) maxOf(System.currentTimeMillis(), guideTimeline.start(channel.id)) else System.currentTimeMillis())
        channelInfo.text = programme?.title ?: channel.name
        val quality = channel.quality(videoInfo[channel.id])?.let { it.label() + (if ((videoInfo[channel.id]?.fps ?: 0f) > 0) "" else " · Provider reported") } ?: "Quality unverified"
        val art = programme?.artwork.orEmpty().ifBlank { channel.logo }
        headerArtwork.scaleType = if (art == channel.logo) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        programmeArtwork.show(if (guideVisible && !sportsVisible) art else "", owner(channel)?.allowHttp == true)
        programmeInfo.text = channelLabel(channel) + "  ·  " + quality + (programme?.let { "  ·  ${GuideAdapter.time(it.start)}–${GuideAdapter.time(it.end)}\n${it.description}" } ?: "\n${epgErrors[channel.id] ?: if (owner(channel)?.id in restoringProgrammes) "Loading saved programme guide…" else if (epgInFlight.any { it == "$generation:${channel.id}" }) "Loading programme guide…" else "No programme information"}")
        val next = programme?.let { now -> guide.programmes[guide.key(channel)]?.firstOrNull { it.start >= now.end } }
        upNextInfo.text = next?.let { "Up next  ·  ${GuideAdapter.time(it.start)}  ${it.title}" }.orEmpty()
        // The short header (channel playing behind the guide) has no room for it.
        upNextInfo.visibility = if (next == null || !guideSolid) View.GONE else View.VISIBLE
    }
    private fun applyFilter() {
        requestLocalMatches()
        val now = System.currentTimeMillis()
        val anyUnavailable = !unavailable.isEmpty
        val hidden = if (!anyUnavailable) 0 else unavailable.snapshot().keys.count { unavailable.contains(it, now) && channelIndex.contains(guide.channels, it) }
        val search = ChannelSearch.Query(query); val searchTerm = search.key
        // This runs over every channel (15,000+ on large playlists) when the guide opens, so each check is skipped when it cannot matter.
        val byPlaylist = browsePlaylist != null || playlistFilters.isNotEmpty()
        val filtered = channelIndex.candidates(guide.channels, browsePlaylist, group).filter { channel ->
            val playlist = if (byPlaylist) playlistId(channel) else ""
            val eligible = !channel.media && !(anyUnavailable && unavailable.contains(channel.id, now)) && (!localOnly || channel.id in localIds) && (!favoritesOnly || channel.id in favorites) && (browsePlaylist == null || playlist == browsePlaylist) && (group == null || channel.group == group) &&
                (searchTerm.isEmpty() || search.matches(channel.searchKey))
            val selectedFilter = (if (byPlaylist) playlistFilters[playlist] else null) ?: filters
            eligible && (selectedFilter.groups.isEmpty() || channel.group in selectedFilter.groups)
        }
        adapter.submit(filtered)
        if (guideVisible) {
            if (focused != null && filtered.none { it.id == focused?.id }) focused = filtered.firstOrNull()
            (focused ?: current)?.let(::showInfo)
            scheduleEpg()
        }
        searchButton.contentDescription = if (query.isEmpty()) "Search" else "Search · filter active"
        val selection = if (localOnly) "Local · ${store.localLocation}" else if (favoritesOnly) "Favorites" else group
        val profileLabel = filters.summary().takeUnless { it == "All channels" && selection != null }
        filterInfo.text = "${counted(filtered.size, "channel")} · " + listOfNotNull(selection, profileLabel, query.takeIf { it.isNotEmpty() }?.let { "Search: ${it.take(40)}" }, if (hidden > 0) "$hidden unavailable hidden" else null).joinToString(" · ")
        val loadingSelection = if (browsePlaylist != null) browsePlaylist in playlistLoading else playlistLoading.isNotEmpty()
        if (filtered.isEmpty() && loadingSelection) filterInfo.text = "Loading channels…"
        emptyInfo.visibility = if (filtered.isEmpty() && guide.channels.isNotEmpty() && !loadingSelection) View.VISIBLE else View.GONE
        emptyInfo.text = if (hidden > 0) "Unavailable channels are temporarily hidden. Retry or restore them in Settings → Temporarily hidden channels." else "No channels match. Try another category, clear Search, or choose Categories in Settings."
        if (localOnly) emptyInfo.text = if (localLoading) "Finding local channels…" else "No local stations matched. Check your city/state in Settings → Local channels and visible categories. Matches use your existing playlist."
        if (::guideTabs.isInitialized) { guideTabs.isVisible = !sportsVisible; allChannelsTab.isSelected = !localOnly; localTab.isSelected = localOnly; catchupTab.isVisible = hasCatchup(); localProgress.isVisible = localOnly && localLoading }
        if (localOnly && localLoading) filterInfo.text = "Finding local channels… · ${store.localLocation}"
        updateGroups()
        showGuideSection()
    }
    private fun showGuideSection() {
        if (!::sportsPanel.isInitialized) return
        if (guideVisible) navigationRail.activate(if (guideSearch.isVisible) "search" else if (sportsVisible) "sports-mode" else "guide-mode")
        categoryColumn.isVisible = !sportsVisible
        sidebar.isVisible = !sportsVisible
        categoryHeading.isVisible = !sportsVisible
        sportsPanel.isVisible = sportsVisible
        timeline.isVisible = !sportsVisible
        times.isVisible = !sportsVisible
        list.isVisible = !sportsVisible
        guideTabs.isVisible = !sportsVisible
        remoteHint.isVisible = !sportsVisible || sportsCalendar?.opened != true
        updateGuideHint()
        if (sportsVisible) {
            emptyInfo.visibility = View.GONE
            scheduleSports()
        }
    }
    private fun updateGroups() {
        if (groupsForChannels !== guide.channels || groupsForOrder !== guide.categoryOrder) {
            val provider = CategoryOrder.provider((if (enabledSources().size > 1) providerViews[source?.id]?.channels.orEmpty() else guide.channels).filter { !it.media }.map { it.group }, guide.categoryOrder)
            providerGroups = if (source?.let(store::usaFirst) == true) CategoryOrder.usaFirst(provider) else provider
            groupsForChannels = guide.channels; groupsForOrder = guide.categoryOrder
        }
        val enabled = enabledSources()
        val activeKey = when {
            sportsVisible || localOnly -> null
            favoritesOnly -> "favorites"
            enabled.size > 1 && browsePlaylist != null -> if (group == null) "playlist-all:$browsePlaylist" else "playlist-group:$browsePlaylist:$group"
            group != null -> "group:$group"
            else -> "all"
        }
        val shape: Any = if (enabled.size > 1) enabled.map { selected -> SidebarPlaylistShape(selected.id, selected.name, groupsFor(selected), playlistFilters[selected.id]?.groups.orEmpty(), store.playlistCollapsed(selected.id), selected.id in playlistLoading) }
            else listOf(providerGroups, filters.groups)
        if (shape == sidebarShape) { sidebarAdapter.activate(activeKey); return }
        sidebarShape = shape
        if (enabled.size > 1) {
            val sections = mutableListOf(GuideSection("All channels", "all", browsePlaylist == null && group == null && !favoritesOnly), GuideSection("Favorites", "favorites", favoritesOnly))
            enabledSources().forEach { selected ->
                val collapsed = store.playlistCollapsed(selected.id)
                sections.add(GuideSection((if (collapsed) "▸ " else "▾ ") + selected.name + if (selected.id in playlistLoading) " …" else "", "playlist:${selected.id}", playlist = selected.id, header = true))
                if (!collapsed) {
                    sections.add(GuideSection("  All channels", "playlist-all:${selected.id}", browsePlaylist == selected.id && group == null && !favoritesOnly, playlist = selected.id))
                    val ordered = groupsFor(selected)
                    val allowed = playlistFilters[selected.id]?.groups.orEmpty()
                    ordered.filter { allowed.isEmpty() || it in allowed }.forEach { category -> sections.add(GuideSection("  " + category.ifBlank { "Uncategorized" }, "playlist-group:${selected.id}:$category", browsePlaylist == selected.id && group == category && !favoritesOnly, selected.id, category)) }
                }
            }
            sidebarAdapter.submit(sections); sidebarAdapter.activate(activeKey); return
        }
        val visibleGroups = providerGroups.filter { filters.groups.isEmpty() || it in filters.groups }
        sidebarAdapter.submit(listOf(GuideSection("All channels", "all", !sportsVisible && !localOnly && !favoritesOnly && (group == null)),
            GuideSection("Favorites", "favorites", !sportsVisible && favoritesOnly)) + visibleGroups.map { GuideSection(if (it in setOf("Sports", "Favorites", "All channels")) "Category · $it" else it.ifBlank { "Uncategorized" }, "group:$it", !sportsVisible && !favoritesOnly && group == it && (group != null)) })
        sidebarAdapter.activate(activeKey)
    }
    private fun requestLocalMatches() {
        val lineup = guide.channels; val location = store.localLocation; val selected = source
        if (localLineup === lineup && localQuery == location && localSourceId == selected?.id.orEmpty()) return
        localTask?.cancel(true); localLineup = lineup; localQuery = location; localSourceId = selected?.id.orEmpty(); localIds = emptySet()
        localLoading = location.isNotBlank() && lineup.isNotEmpty() && selected != null
        localEditor?.updateMatches(0, localLoading)
        if (!localLoading || selected == null) return
        localTask = localWorker.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val matches = runCatching {
                val fingerprint = LocalMatchCache.fingerprint(lineup, location)
                val file = "local-matches-${selected.id}.enc"
                LocalMatchCache.decode(runCatching { store.read(file) }.getOrNull(), fingerprint) ?: localStations.find(lineup, location).also {
                    if (!Thread.currentThread().isInterrupted) runCatching { store.write(file, LocalMatchCache.encode(fingerprint, it)) }
                }
            }.getOrDefault(emptySet())
            if (Thread.currentThread().isInterrupted) return@submit
            handler.post { if (!closed && source?.id == selected.id && localLineup === lineup && localQuery == location) {
                localIds = matches; localLoading = false; localEditor?.updateMatches(matches.size, false)
                if (localOnly) { applyFilter(); if (localTab.hasFocus() && adapter.itemCount > 0) focusChannelAt(0) }
            } }
        }
    }
    private fun playingInGuide(channel: Channel) =
        channel.id == current?.id && hasPlayedChannel && player.playerError == null

    private fun updateGuideHint() {
        if (!::remoteHint.isInitialized || !guideVisible) return
        val hint = when {
            sportsVisible -> "OK Watch    Hold OK Options or add league    ↑ Filters    Hold Back Full screen"
            sidebar.hasFocus() -> {
                if (sidebarAdapter.focusedSection()?.header == true) "OK Expand or collapse    → Channels    ← Menu    Back Menu"
                else "OK Open    → Channels    ← Menu    Back Menu"
            }
            timeline.hasFocus() -> "OK Change time    ↓ Channels    ↑ Filters    Back Channels"
            navigationRail.hasFocus() -> if (current == null) "OK Open    → Guide" else "OK Open    → Guide    Back Full screen"
            guideTabs.hasFocus() -> "OK Open    ↓ Channels    ↑ Menu"
            adapter.itemCount == 0 -> "← Categories    Back Return"
            else -> {
                val action = when {
                    ::multiview.isInitialized && multiview.browsing -> "Add channel"
                    store.guideOpenFullscreen -> "Watch live"
                    (focused ?: current)?.let(::playingInGuide) == true -> "Full screen"
                    else -> "Preview"
                }
                if (nowButton.isSelected) "OK $action    Hold OK Favorite    ← Categories    → Later    Hold Back Full screen"
                else "OK $action    Hold OK Favorite    ← Earlier    → Later    Back Now"
            }
        }
        if (remoteHint.text != hint) remoteHint.text = hint
    }
    private fun updateTimes() {
        times.invalidate()
        nowButton.isSelected = !guideTimeline.ahead((focused ?: current)?.id)
        updateGuideHint()
    }
    private fun showGuide(show: Boolean) {
        // Anything that brings the guide back ends the way back to an earlier search.
        if (show) { searchReturn = null; quickGameStep = null }
        val returningToGuide = show && !guideVisible
        if (show != guideVisible) Diagnostics.action(if (show) "Guide shown" else "Guide hidden")
        if (returningToGuide) navigationRail.prepareForContent()
        closeDetails()
        // An error already on screen moves out of the page's way, however the page was opened (Back, Guide, the games bar):
        // full screen brings it back.
        if (show && retryPanel.isVisible && !library.opened) { retryPanel.visibility = View.GONE; failedBehindPage = true; retryReturnFocus = null }
        if (!show && ::searchPanel.isInitialized && searchPanel.isVisible) dismissSearch()
        if (!show) {
            clearFastScroll()
            handler.removeCallbacks(settledGuideHeader)
            lastGuideRepeat = -1L
            guideSearch.hideKeyboard(); if (::voiceInput.isInitialized) voiceInput.stop(); voiceSearchPending = false }
        if (!show || !sportsVisible) {
            stopSportsPrefetch()
            // The provider's event names keep coming in: the cards are made ready in the background while Sports is closed.
            cancelSportsExtras(names = false)
        }
        guideVisible = show; guidePanel.visibility = if (show) View.VISIBLE else View.GONE
        if (show) updateTimes()
        // Sports on screen does its own searching; the background pass makes way however Sports was reached.
        if (show && sportsVisible) stopSportsBackground()
        sportsIndexWanted = false
        if (show && !sportsVisible) scheduleProgrammeIndex() else pauseProgrammeIndex()
        if (show && sportsVisible) sportsPanel.resumeImages() else sportsPanel.pauseImages()
        handler.removeCallbacks(hideNowPlaying); nowPlaying.hide(immediate = true)
        layoutGuideSurface()
        if (show) { if (returningToGuide) focusChannel(); showNavigation(if (guideSearch.isVisible) "search" else if (sportsVisible) "sports-mode" else "guide-mode"); if (!returningToGuide) focusChannel(); if (sportsVisible) scheduleSports() }
        else { navigationRail.visibility = View.GONE; navigationRail.prepareForContent(); updateDockHint(); ++focusEpoch; showNowPlaying(); syncFailure() }
        scheduleEpg(); syncReplayDiscovery(); syncScoreStrip()
        if (show && sportsQualityChanged) {
            sportsQualityChanged = false
            if (sportsVisible && sportsPanel.watching) selectedGame?.takeUnless { it.state == "post" }?.let { selectGame(it) }
        }
    }
    private fun layoutGuideSurface() {
        val preview = guideVisible && store.smallPreview && !(sportsVisible && !sportsPanel.watching)
        val searchInset = if (guideSearch.isVisible) dp(60) else 0
        if (!::multiview.isInitialized || !multiview.active || guideVisible) video.layoutParams = if (preview) FrameLayout.LayoutParams(dp(320), dp(180), Gravity.TOP or Gravity.END).apply { topMargin = dp(18) + searchInset; marginEnd = dp(18) } else FrameLayout.LayoutParams(-1, -1)
        headerSurface.visibility = if (sportsVisible) View.GONE else View.VISIBLE
        sportsPanel.previewMode(preview && sportsVisible)
        headerInfo.setPadding(dp(12), dp(6), dp(if (preview) 348 else 12), dp(6))
        headerSurface.layoutParams = LinearLayout.LayoutParams(-1, dp(if (preview) 188 else 104))
        previewCaption.layoutParams = FrameLayout.LayoutParams(dp(320), dp(20), Gravity.TOP or Gravity.END).apply { topMargin = dp(178) + searchInset; marginEnd = dp(18) }
        // With the channel in the small preview nothing shows behind the guide, so it is painted solid: same look, less work per frame.
        if (guideSolid != preview) { guideSolid = preview; guidePanel.background = GuideTheme.guideBackground(store.guideOpacity, preview) }
        if (preview) root.bringChildToFront(video) else root.bringChildToFront(guidePanel)
        keepCalendarClear()
        listOf(previewCaption, nowPlaying, loadingPanel, playbackLoading, retryPanel, favoriteFeedback).forEach(root::bringChildToFront)
        onboarding?.takeIf { it.opened }?.let(root::bringChildToFront)
        previewCaption.visibility = if (preview) View.VISIBLE else View.GONE
        previewCaption.text = if (current == null) "Select a channel" else if (failedBehindPage) unavailableCaption() else "Full screen · ${current?.name}"
        positionPlaybackLoading()
    }
    private fun showNowPlaying() {
        if (onboarding?.opened == true) return
        if (onDemand != null) return
        // A games bar pinned at the bottom keeps the banner: it sits just above the bar, as a cable box's banner would.
        val aboveBar = ::scoreStrip.isInitialized && scoreStrip.isVisible && store.scoreOverlayPosition == "Bottom"
        (nowPlaying.layoutParams as FrameLayout.LayoutParams).let { layout ->
            val margin = dp(24) + if (aboveBar) scoreStrip.height.coerceAtLeast(dp(110)) else 0
            if (layout.bottomMargin != margin) { layout.bottomMargin = margin; nowPlaying.layoutParams = layout }
        }
        val channel = current ?: return
        handler.removeCallbacks(hideNowPlaying)
        val now = System.currentTimeMillis(); val show = guide.at(channel, now)
        val next = guide.programmes[guide.key(channel)]?.firstOrNull { it.start >= (show?.end ?: now) }
        val number = adapter.numberOf(channel)
        nowPlaying.update(channel, show, videoInfo[channel.id], now, number, next,
            if (watchingSportsGame()) "▲▼ Next game    ${gamesBarHint()} Games    OK Streams    Back Sports"
                else "OK Details    ${gamesBarHint()} Games    ← Last channel    Back Guide")
        nowPlaying.message(audioWarning())
        nowPlaying.reveal()
        handler.postDelayed(hideNowPlaying, 2800)
    }
    private fun search() = openSearch(query, fromLibrary = ::library.isInitialized && library.opened, listen = true)
    /** What a search result opened: Back from it returns to these results, on that result. */
    private data class SearchReturn(val query: String, val section: String, val kind: String, val result: String, val channel: String? = null)
    private var searchReturn: SearchReturn? = null
    /** Search was opened from Library: closing it returns there, not to the channel guide. */
    private var searchFromLibrary = false
    /** Back in Library: from the page a search result opened, back to the results; otherwise Library's own Back. */
    private fun libraryBack() {
        searchReturn?.takeIf { it.channel == null && library.atSearchEntry }?.let { library.dismiss(); returnToSearch(it); return }
        library.back()
    }
    private fun returnToSearch(back: SearchReturn) {
        searchReturn = null; library.leaveSearchEntry()
        openSearch(back.query, fromLibrary = searchFromLibrary, listen = false)
        searchPanel.restore(back.section, back.kind, back.result)
    }
    private fun openSearch(initial: String, fromLibrary: Boolean, listen: Boolean = initial.isBlank()) {
        searchFromLibrary = fromLibrary
        if (vodRequest != null) closeVodStart(restore = false)
        hideSettings()
        if (::library.isInitialized && library.opened) library.dismiss()
        if (onDemand != null) returnToLive()
        sportsVisible = false
        showGuide(true); group = null; favoritesOnly = false; localOnly = false; applyFilter()
        query = initial.trim().take(128).trimEnd(); guideSearch.setQuery(query); guideSearch.visibility = View.VISIBLE; showGuide(true)
        searchedDemand = emptyList(); searchLoading = false; searchWarning = ""
        handler.removeCallbacks(filterSearch); ++focusEpoch; pendingFocusList = null
        searchPanel.recent = store.recentSearches
        searchPanel.show(query); root.bringChildToFront(searchPanel); showNavigation("search")
        updatePlaylistSearch()
        guideSearch.message(""); guideSearch.input.requestFocus()
        // Keep OK available for typing. Back from a result never starts another microphone session.
        if (listen && started && store.autoVoiceSearch && android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) voiceInput.start()
            else if (!store.voicePermissionAsked) voiceSearch()
        }
    }
    private fun watchVodFromBeginning() {
        val programme = current?.let { guide.at(it, System.currentTimeMillis()) } ?: return
        val request = VodStart.request(programme) ?: return
        vodReturnGuide = guideVisible
        library.dismiss(); vodEpisodeResolving = false; vodSeriesChoice = null
        clearGuideSearch(); closeDetails(); showGuide(false); ++focusEpoch; pendingFocusList = null
        vodRequest = request; vodMode = if (request.episode == null) "movie" else "series"
        val matches = enabledSources().flatMap { library.repository.matches(it, request) }
        if (matches.isEmpty()) { vodRequest = null; toast("No matching VOD title is saved for this programme yet"); return }
        vodStartPanel.open(request); root.bringChildToFront(vodStartPanel); renderVodStart(matches, false, "")
    }
    private fun requestVodStart() {
        val request = vodRequest ?: return
        renderVodStart(enabledSources().flatMap { library.repository.matches(it, request) }, false, "")
    }
    private fun renderVodStart(items: List<OnDemand>, busy: Boolean, warning: String) {
        if (vodEpisodeResolving) return
        val request = vodRequest ?: return
        val found = VodStart.best(request, items)
        if (found != null) { playVodStart(found); return }
        vodStartPanel.results(VodStart.choices(request, items), busy, warning, vodMode, ::playVodStart)
    }
    private fun closeVodStart(restore: Boolean = true) {
        library.cancelStart(); vodEpisodeResolving = false; vodSeriesChoice = null
        vodRequest = null; vodStartPanel.dismiss(); playlistSearch.pause()
        if (restore) showGuide(vodReturnGuide)
    }
    private fun playVodStart(item: OnDemand) {
        val request = vodRequest ?: return
        if (item.kind != "series") { closeVodStart(restore = false); playOnDemand(item, 0L); return }
        if (vodEpisodeResolving) return
        vodEpisodeResolving = true; vodSeriesChoice = item
        vodStartPanel.openingEpisode(request.season, request.episode)
        library.resolveEpisode(item, request.season, request.episode) { result ->
            if (!started || vodRequest !== request) return@resolveEpisode
            vodEpisodeResolving = false
            result.onSuccess { episode -> closeVodStart(restore = false); playOnDemand(episode, 0L) }
                .onFailure { failure -> vodStartPanel.results(emptyList(), false, failure.message.orEmpty().ifBlank { "This episode could not be opened. Retry or browse Library." }, "series", ::playVodStart) }
        }
    }
    private fun updatePlaylistSearch() {
        if (!::searchPanel.isInitialized || !searchPanel.isVisible) return
        searchedDemand = emptyList(); searchedLive = emptyList(); searchedMedia = emptyList(); searchLoading = enabledSources().any { it.kind == "xtream" } && query.isNotBlank(); searchWarning = ""
        searchServer()
        searchLivePlaylist()
        source?.let { playlistSearch.search(it, query, enabledSources().flatMap { selected -> library.knownTitles(selected).map { item -> item.copy(playlistId = selected.id) } }) }
    }

    private fun cancelResultSearch() {
        ++serverSearchEpoch; serverSearchTask?.cancel(true); serverSearchTask = null
        ++liveSearchEpoch; liveSearchTask?.cancel(true); liveSearchTask = null
    }

    private fun searchServer() {
        serverSearchTask?.cancel(true); val token = ++serverSearchEpoch
        searchedServer = emptyList(); serverSearchFailed = false
        val server = jellyfinServers.firstOrNull(); val words = query.trim()
        serverSearchBusy = server != null && ChannelSearch.key(words).length >= 2
        if (!serverSearchBusy || server == null) return
        serverSearchTask = serverSearchWorker.submit {
            val found = runCatching { Jellyfin.search(server, words) }
            handler.post {
                if (closed || token != serverSearchEpoch || !searchPanel.isVisible || guideSearch.query() != words) return@post
                searchedServer = found.getOrDefault(emptyList())
                serverSearchFailed = found.isFailure
                serverSearchBusy = false
                renderPlaylistSearch()
            }
        }
    }
    private fun searchLivePlaylist() {
        liveSearchTask?.cancel(true)
        val token = ++liveSearchEpoch
        val words = query.trim()
        val term = ChannelSearch.key(words)
        val snapshot = guide
        val index = programmeIndex
        val legacy = playlists.legacySource
        liveSearchBusy = term.isNotBlank()
        renderPlaylistSearch()
        if (term.isBlank()) return
        liveSearchTask = liveSearchWorker.submit {
            val matches = PlaylistLiveSearch.find(snapshot, index, ChannelSearch.Query(words), System.currentTimeMillis(), legacy)
            val (media, live) = matches.partition { it.channel.media }
            val movies = media.map { (channel) -> OnDemand("m3u:${channel.id}", channel.name, channel.group, channel.url, playlistId = channel.playlistId.ifBlank { legacy }) }
            handler.post {
                if (!closed && token == liveSearchEpoch && guideSearch.query() == words && guide.channels === snapshot.channels && searchPanel.isVisible) {
                    searchedLive = live; searchedMedia = movies; liveSearchBusy = false; renderPlaylistSearch()
                }
            }
        }
    }

    private fun renderPlaylistSearch() {
        val now = System.currentTimeMillis()
        val showPlaylist = enabledSources().size > 1
        val live = searchedLive.map { (channel, programme) ->
            val provider = owner(channel)
            val playing = programme != null && now in programme.start until programme.end
            val status = when {
                playing -> "${((programme.end - now + 59_999) / 60_000).coerceAtLeast(1)}m left"
                programme != null && programme.start > now -> "Starts ${GuideClock.time(programme.start)}"
                else -> ""
            }
            val progress = if (playing) ((now - programme.start).toDouble() / (programme.end - programme.start) * 100).toInt().coerceIn(0, 100) else -1
            PlaylistSearchChannel(channel, provider?.name.orEmpty().takeIf { showPlaylist }.orEmpty(),
                programme?.title ?: "No programme information", status, progress, provider?.allowHttp == true) {
                val back = SearchReturn(query, "live", searchPanel.kindShown, "live:${channel.id}", channel.id)
                clearGuideSearch(); if (current?.id != channel.id || !hasPlayedChannel || player.playerError != null) tune(channel); showGuide(false)
                searchReturn = back
            }
        }
        // One card per movie: the versions a provider lists (4K, 4K Dolby Vision…), copies remembered from watch history, and
        // the same movie on another playlist all open one details page, which lists every copy. The active playlist's leads.
        val order = (listOfNotNull(source?.id) + enabledSources().map { it.id }).distinct()
        // A title the media server has is shown once, as the server's: its page offers the playlists' copies as a backup.
        val serverFound = SearchTitles.server(searchedServer)
        // A playlist's episode of a show the server stands for is left out with its series (see [SeriesCopies.listed]).
        val playlistFound = searchedDemand + searchedMedia
        val matcher = SearchTitles.Matches(serverFound)
        val byServer = playlistFound.mapNotNull { copy -> matcher.owner(copy, complete = searchedServer.size < 40)?.let { it.id to copy } }.groupBy({ it.first }, { it.second })
        val covered = byServer.values.flatten().toHashSet()
        val coveredShows = SeriesCopies.keys(covered.filter { it.kind == "series" })
        fun cardKey(item: OnDemand) = if (item.playlistId.isBlank() || item.playlistId == playlists.legacySource) item.id else "${item.playlistId}:${item.id}"
        val works = playlistFound.filterNot { item -> item in covered || SeriesCopies.listed(item, coveredShows)
        }.groupBy { item -> MovieVersions.work(item) ?: "${item.playlistId}:${item.id}" }
        val movies = works.values.map { copies ->
            val pick = copies.minByOrNull { copy -> order.indexOf(copy.playlistId).let { if (it < 0) order.size else it } } ?: copies.first()
            if (copies.size > 1) pick.copy(title = MovieVersions.title(pick.title)) else pick
        }
        fun metadata(item: OnDemand, copies: List<OnDemand>, versions: Int = 0): String {
            val sources = copies.mapNotNull { owner(it)?.name }.distinct().joinToString(", ")
            return listOfNotNull(item.year, if (item.kind == "episode") "Season ${item.season} · Episode ${item.episode}" else null,
                sources, if (versions > 1) counted(versions, "version") else null, item.genre).filter(String::isNotBlank).joinToString(" · ")
        }
        val serverCards = serverFound.map { item ->
            val server = owner(item)
            val backups = byServer[item.id].orEmpty()
            val info = metadata(item, listOf(item) + backups, library.knownVersionCount(item))
            PlaylistSearchPoster("${item.playlistId}:${item.id}", item.kind, LibraryPosterTile.Content(item.title, info, item.poster),
                server?.allowHttp == true, backdrop = item.backdrop, aliases = backups.mapTo(mutableSetOf(), ::cardKey)) {
                val back = SearchReturn(query, "vod", searchPanel.kindShown, "${item.playlistId}:${item.id}")
                clearGuideSearch(); showGuide(false); nowPlaying.hide(immediate = true); library.openSearchResult(item, fromSearch = true, copies = byServer[item.id].orEmpty()); showNavigation("library")
                searchReturn = back
            }
        }
        // One card per series too: the active playlist's copy opens, and its page offers the others as sources.
        val series = SeriesCopies.keys(movies)
        val groups = SeriesCopies.group(movies)
        val titles = groups.map { found ->
            val copies = if (found.size == 1) found else found.map { it.copy(playlistId = owner(it)?.id ?: it.playlistId) }.sortedBy { copy -> order.indexOf(copy.playlistId).let { if (it < 0) order.size else it } }
            val item = copies.first()
            val key = cardKey(item)
            val provider = owner(item)
            val variants = MovieVersions.work(item)?.let(works::get) ?: copies
            val subtitle = metadata(item, variants, if (item.kind == "movie") variants.distinctBy(::cardKey).size else 0)
            // No badge on the poster: Search names the kind above the grid, as Library's spotlight does.
            val content = LibraryPosterTile.Content(if (copies.size > 1) MovieVersions.title(item.title) else item.title, subtitle, item.poster)
            PlaylistSearchPoster(key, item.kind, content, provider?.allowHttp == true, SeriesCopies.listed(item, series),
                backdrop = item.backdrop, aliases = variants.mapTo(mutableSetOf(), ::cardKey)) {
                val back = SearchReturn(query, "vod", searchPanel.kindShown, key)
                clearGuideSearch(); showGuide(false); nowPlaying.hide(immediate = true); library.openSearchResult(item, fromSearch = true, copies = copies.takeIf { it.size > 1 }.orEmpty()); showNavigation("library")
                searchReturn = back
            }
        }
        // Titles named like the search come first ("Show", then its spin-offs), whichever source has them; the server's
        // looser matches (a word in the description) last. Each source's own order stands within a rank.
        val ranked = serverFound.map { SearchTitles.match(query, it) }.zip(serverCards) + groups.map { SearchTitles.match(query, it.first()) }.zip(titles)
        searchPanel.submit(query, live, ranked.sortedBy { it.first }.map { it.second }.distinctBy { it.key }, searchLoading || liveSearchBusy || serverSearchBusy, searchWarning, serverSearchFailed)
    }
    private fun finishSearch(close: Boolean) {
        voiceInput.stop(); voiceSearchPending = false
        handler.removeCallbacks(filterSearch); query = guideSearch.query(); applyFilter(); guideSearch.hideKeyboard()
        if (close && searchFromLibrary) {
            // Opened from Library: Back returns there, and the guide keeps no filter it was never asked for.
            searchFromLibrary = false; searchReturn = null; clearGuideSearch(); applyFilter(); openLibrary(); return
        }
        if (close) {
            // Closing Search keeps its words as a guide filter. Words that match no channel (a movie, say) would leave the
            // guide empty, with only the tabs above it for the remote, and Back with no row to return to: drop the filter.
            if (query.isNotEmpty() && adapter.channels.isEmpty()) { clearGuideSearch(); applyFilter() } else dismissSearch()
            showGuide(true); focusChannel()
        }
        else { updatePlaylistSearch(); searchPanel.focusResults() }
    }
    private fun voiceSearch() {
        if (!guideSearch.isVisible) return
        guideSearch.hideKeyboard(); ++focusEpoch; guideSearch.voice.requestFocus()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (voiceSearchPending) return
            voiceSearchPending = true
            store.voicePermissionAsked = true
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1001)
        } else voiceInput.start()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1001 || !voiceSearchPending) return
        voiceSearchPending = false
        if (!guideSearch.isVisible || !started) return
        if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) voiceInput.start()
        else guideSearch.message("Microphone off. Select the field to type, or allow microphone access in Android settings.")
    }
    private fun saveGameReminders() {
        val bytes = reminders.json().toString().toByteArray()
        cacheWrites.execute { runCatching { store.write("game-reminders.enc", bytes) } }
    }
    private fun checkGameReminders() {
        if (!started || !::reminders.isInitialized || !::reminderBanner.isInitialized) return
        val now = System.currentTimeMillis()
        val due = reminders.due(now)
        if (reminderPending == null && reminderGame == null) due.firstOrNull()?.let { reminderPending = it to now }
        reminderPending?.let { (game, checked) ->
            if (!reminders.has(game) || due.none { it.key == game.key } || now - checked > 120000L) reminderPending = null
            else if (reminderGame == null && !gameWatchPanel.isVisible && !vodStartPanel.isVisible &&
                onboarding?.opened != true && android.os.SystemClock.elapsedRealtime() - lastInputAt >= 800L &&
                (currentFocus?.rootView === window.decorView || currentFocus == null) &&
                player.playWhenReady && (current != null || onDemand != null)) {
                reminderGame = game; reminderReturnFocus = currentFocus
                reminderBackPressed = false; root.bringChildToFront(reminderBanner); reminderBanner.show(game)
                handler.removeCallbacks(hideReminder); handler.postDelayed(hideReminder, 30000)
                reminderPending = null
            }
        }
        if (reminderChecking || now - reminderCheckedAt in 0 until 30000L) return
        val stored = reminders.json().toString(); reminders.update(emptyList(), now)
        if (stored != reminders.json().toString()) saveGameReminders()
        val targets = reminders.targets(now); reminderCheckedAt = now
        if (targets.isEmpty()) return
        reminderChecking = true
        reminderWorker.execute {
            val events = runCatching { SportsSchedule.reminderEvents(targets) }.getOrDefault(emptyList())
            handler.post {
                reminderChecking = false
                if (!closed) {
                    val before = reminders.json().toString()
                    val ready = reminders.update(events, System.currentTimeMillis())
                    if (reminderPending?.first?.key?.let { key -> ready.none { it.key == key } } == true) reminderPending = null
                    if (before != reminders.json().toString()) saveGameReminders()
                    if (reminderPending == null && reminderGame == null) ready.firstOrNull()?.let { reminderPending = it to System.currentTimeMillis() }
                }
            }
        }
    }
    private fun dismissGameReminder() {
        handler.removeCallbacks(hideReminder)
        if (::reminderBanner.isInitialized) reminderBanner.visibility = View.GONE
        reminderGame?.let { reminders.delivered(it); saveGameReminders() }
        reminderGame = null; reminderBackPressed = false
        reminderReturnFocus?.takeIf { it.isShown }?.requestFocus(); reminderReturnFocus = null
    }
    private fun watchGameReminder() {
        val reminder = reminderGame ?: return
        // A scheduled reminder can precede the scoreboard's delayed live flag.
        // Search current EPG/title coverage without falsifying the saved scoreboard.
        val game = reminder.copy(state = "in")
        val now = System.currentTimeMillis()
        val event = LiveEvent(reminder.eventId, reminder.teams.map { it.id }.toSet(), reminder.start, reminder.state, reminder.networks, reminder.scores, reminder.logos, reminder.status, league = reminder.leagueId, records = reminder.records)
        liveSports = liveSports.copy(events = liveSports.events.filterNot { it.id == event.id && it.league == event.league } + event)
        selectedGame = game; sportsTeam = "today"
        reminderWatchReturnSports = sportsVisible
        dismissGameReminder(); multiview.close(); sportsVisible = true; clearGuideSearch(); showGuide(false)
        gameWatchPanel.open(game); root.bringChildToFront(gameWatchPanel)
        selectGame(game, autoWatch = true)
        checkLiveSports(force = true)
    }
    private fun cancelReminderWatch() {
        ++sportsMatchEpoch; sportsMatchTask?.cancel(true); sportsMatchTask = null
        gameWatchPanel.dismiss(); clearSportsPlayback(); sportsPanel.back(); sportsVisible = reminderWatchReturnSports
    }
    private fun checkLiveSports(force: Boolean = false) {
        if (!store.sportsLeaguesChosen) return
        val now = System.currentTimeMillis()
        val scope = if (sportsVisible && guideVisible) sportsTeam else "live"
        val day = SportsSchedule.selectedDate(scope)
        if (liveSportsChecking) { if (force || day != liveSportsDay) liveSportsAgain = true; return }
        if (!force && day == liveSportsDay && now - liveSportsAttempt < 60000) return
        if (day != liveSportsDay) liveSports = LiveSportsSnapshot.EMPTY
        liveSportsDay = day; liveSportsTeamScope = scope
        liveSportsChecking = true; liveSportsAttempt = now; ++liveSportsRequest; val requestedDay = day
        liveSportsTask = liveSportsWorker.submit {
            val result = runCatching { liveSportsLoader() }.getOrDefault(LiveSportsSnapshot.EMPTY)
            handler.post { if (!closed) {
                Diagnostics.sports("Scoreboard finished · ${result.events.size} games · ${result.leagues.size} leagues", keep = true)
                liveSportsChecking = false; if (liveSportsDay == requestedDay) { liveSports = liveSports.mergeRefresh(result, complete = true); rememberScores(liveSports); reorderEpgForGames() }
                if (liveSportsAgain) { liveSportsAgain = false; checkLiveSports(force = true) }
                else retrySportsSoonIfMissing()
                scheduleSports(); updateScoreStrip()
            } }
        }
    }
    /**
     * A first load that misses its deadline used to leave Sports empty (only RedZone) until the next minute-long poll.
     * When the league on screen is still missing, try again within seconds, a few times, before falling back to the poll.
     */
    private fun retrySportsSoonIfMissing() {
        handler.removeCallbacks(retryLiveSports)
        val leagues = sportsLeagueFilter()
        val missing = sportsVisible && guideVisible && (liveSports.leagues.isEmpty() || leagues != null && leagues.any { it !in liveSports.leagues })
        if (!missing) { liveSportsQuickRetries = SPORTS_QUICK_RETRIES; return }
        if (liveSportsQuickRetries <= 0) return
        liveSportsQuickRetries--
        handler.postDelayed(retryLiveSports, SPORTS_QUICK_RETRY_MS)
    }
    private fun scheduleSports() {
        if (!sportsVisible || !guideVisible || closed) return
        if (!sportsRenderPending) { sportsRenderPending = true; handler.postDelayed(renderSports, 120) }
    }
    private var sportsExtrasNotBefore = 0L
    private val resumeSportsExtras = Runnable { scheduleSports() }
    private fun sportsExtrasDelay(): Long {
        val now = android.os.SystemClock.uptimeMillis()
        return maxOf(0L, sportsExtrasNotBefore - now, lastInputAt + 800 - android.os.SystemClock.elapsedRealtime())
    }
    private fun scheduleSportsExtrasWhenReady() {
        if (liveSportsChecking) return // The scoreboard's completion schedules a fresh render.
        handler.removeCallbacks(resumeSportsExtras)
        handler.postDelayed(resumeSportsExtras, sportsExtrasDelay())
    }
    private fun cancelSportsExtras(names: Boolean = true) {
        handler.removeCallbacks(resumeSportsExtras)
        sportsCoverageTask?.cancel(true)
        sportsDestinationTask?.cancel(true)
        if (names && eventNamesTask?.cancel(true) == true) eventNamesAt = 0L
    }
    private var sportsCoverageFound: Triple<Guide, Long, List<SportsCoverage>>? = null
    private var sportsCoverageTask: java.util.concurrent.Future<*>? = null
    private fun startSportsCoverage(snapshot: Guide, hidden: Map<String, Long>, now: Long) {
        sportsCoverageTask = sportsDestinationWorker.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val began = android.os.SystemClock.elapsedRealtime()
            val found = runCatching { SportsGuideCoverage.find(snapshot, now) { SportsStreams.video(it) && (hidden[it.id] ?: 0) <= now } }.getOrNull() ?: return@submit
            if (Thread.currentThread().isInterrupted) return@submit
            handler.post {
                if (closed || !started || !sportsVisible || !guideVisible || guide !== snapshot) return@post
                Diagnostics.sports("Guide read for other live sports in ${android.os.SystemClock.elapsedRealtime() - began} ms · ${found.size} found")
                val changed = sportsCoverageFound?.takeIf { it.first === snapshot }?.third != found
                sportsCoverageFound = Triple(snapshot, now, found)
                if (changed) scheduleSports()
            }
        }
    }
    private fun refreshSports() {
        if (!sportsVisible || !guideVisible || !started || closed || !store.sportsLeaguesChosen) return
        ensureSportsLeague()
        rememberScores(liveSports)
        if (sportsComputing) { sportsDirty = true; return }
        checkLiveSports(); handler.removeCallbacks(pollLiveSports); handler.postDelayed(pollLiveSports, 60000)
        sportsComputing = true
        val liveSnapshot = liveSports; val checkingSnapshot = liveSportsChecking
        val epoch = ++sportsEpoch; val sourceEpoch = generation; val snapshot = guide
        val followed = store.followedTeams; val selectedTeam = sportsTeam; val selectedLeague = sportsBrowseLeague; val selectedLeagues = sportsLeagueFilter(); val leagues = store.sportsLeagues; val favoriteSnapshot = favorites; val qualitySnapshot = videoInfo.toMap()
        val replaySnapshot = replayCache.toMap(); val selectedSourceId = source?.id
        val redZoneProfile = sportsStreamFilters(); val hidden = unavailable.snapshot()
        val now = System.currentTimeMillis()
        // Golf, tennis, racing and fights come from reading every channel's guide listing, which takes seconds on a TV box.
        // The games never wait for that: they use the last result for this guide, and a fresh one joins when it is ready.
        val wantCoverage = selectedTeam == "live" && selectedLeague == null
        val knownCoverage = sportsCoverageFound?.takeIf { it.first === snapshot }
        val coverageFound = if (wantCoverage) knownCoverage?.third.orEmpty() else emptyList()
        sportsTask = sportsWorker.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val rawGames = if (selectedTeam == "followed") SportsSchedule.followedGames(liveSnapshot, followed, now) else {
                // A fight promotion's Today lists its fight nights (yesterday's, today's and the next), not only today's:
                // weeks often pass between them.
                val scope = if (selectedTeam == "today" && selectedLeague != null && selectedLeagues?.size == 1 && SportsLeagues.events(selectedLeague)) "league:$selectedLeague" else selectedTeam
                val scheduled = SportsSchedule.games(liveSnapshot, snapshot, scope, favoriteSnapshot, now, matchChannels = false)
                // A league on Today leads with each followed team's game, even on a day the team does not play.
                val mine = if (selectedTeam == "today" && selectedLeagues != null) selectedLeagues.flatMap { SportsSchedule.followedNext(liveSnapshot, followed, it, now) }
                    else if (selectedTeam == null || selectedTeam.startsWith("league:")) followed.flatMap { team -> SportsSchedule.games(liveSnapshot, snapshot, team, favoriteSnapshot, now, matchChannels = false) }
                        .filter { selectedTeam == null || selectedTeam == "league:${it.leagueId}" }
                    else emptyList()
                (scheduled + mine).distinctBy { it.key }
            }
            val inLeague = rawGames.filter { it.leagueId in leagues && (selectedLeagues == null || it.leagueId in selectedLeagues) }
            // Live now also lists golf, tennis, racing and fights the guide marks as live (no scoreboard for those).
            // A fight the guide marks live is left out when a fight night's card already names both of its fighters.
            // The same goes for a race or tournament whose card names it.
            val fightNights = rawGames.filter { SportsLeagues.events(it.leagueId) && it.state == "in" }
            val coverage = coverageFound.filterNot { item -> fightNights.any { game -> game.teams.all { fighter -> fighter.aliases.any { item.title.contains(it, true) } } } }
                .map { item -> item.copy(channels = item.channels.sortedWith(SportsStreams.preferenceComparator(redZoneProfile, qualitySnapshot))) }
            val shown = SportsPanel.ordered(inLeague.filter { selectedTeam == "live" || !store.sportsFollowedOnly || it.teams.any { team -> team.id in followed } }, followed, now)
            val hiddenByTeams = inLeague.size - shown.size
            // Live now is Sports' home page, as on a TV service's sports tab: the live games, then today's next games and
            // today's results across every chosen league, so it never stands empty on a quiet afternoon.
            val games = if (selectedTeam == "live") SportsHome.live(shown, followed) + SportsHome.after(SportsSchedule.games(liveSnapshot, snapshot, "today", favoriteSnapshot, now, matchChannels = false)
                .filter { it.leagueId in leagues && it.key !in shown.mapTo(hashSetOf()) { game -> game.key } }, followed, now) else shown
            // A game that ends leaves Live now; a card held in place before the cursor shows its final score instead.
            val ended = if (selectedTeam == "live") SportsSchedule.games(liveSnapshot, snapshot, "today", favoriteSnapshot, now, matchChannels = false)
                .filter { it.state == "post" }.associateBy { it.key } else emptyMap()
            handler.post {
                if (epoch == sportsEpoch) sportsComputing = false
                if (closed || sourceEpoch != generation || epoch != sportsEpoch || !sportsVisible) return@post
                if (selectedTeam != sportsTeam || selectedLeague != sportsBrowseLeague || selectedLeagues != sportsLeagueFilter()) { sportsDirty = false; scheduleSports(); return@post }
                // More scores arrived while these cards were prepared. Show these anyway and prepare again: waiting for a result
                // nothing has overtaken shows nothing at all until the last league answers, then everything at once.
                val newer = liveSnapshot !== liveSports
                Diagnostics.sports("Prepared ${games.size} games in ${System.currentTimeMillis() - now} ms${if (newer) " · newer scores already in" else ""}")
                val browsing = sportsPanel.browsingGames
                if (browsing) selectedGame = games.firstOrNull { it.key == selectedGame?.key } ?: games.firstOrNull()
                val scanning = checkingSnapshot && (selectedLeague?.let { it !in liveSnapshot.leagues } ?: liveSnapshot.leagues.isEmpty())
                val progress = when {
                    scanning -> "Updating sports…"
                    !liveSports.fresh(now) || liveSports.leagues.isEmpty() -> "Schedule unavailable · Saved games are shown · Retrying automatically"
                    else -> "${when (selectedTeam) { "today" -> "Today · Your leagues"; "live" -> "Top games · Your leagues"; "followed" -> "My teams · This week"; null -> "All games"; else -> "Team / league scoreboard" }} · ${games.size} ${if (games.size == 1) "game" else "games"} · ESPN schedule"
                }
                sportsPanel.setSpoilers(spoilers()); sportsPanel.setLeagues(selectedLeague?.let { setOf(it) } ?: leagues); sportsPanel.setLeagueFilter(selectedLeague); sportsPanel.submit(games, followed, selectedTeam, progress, scanning, hiddenByTeams, coverage, ended); scheduleScoreDelay()
                if (browsing) selectedGame?.let(::showGameInfo) ?: run {
                    channelInfo.text = "Sports"; programmeInfo.text = "Today shows games across every supported league, whether or not you follow the teams. Select a poster to find playlist coverage. Live, upcoming and final status come from the scoreboard."
                }
                if (!newer) {
                    queueSportsPrefetch(games)
                    if (!liveSportsChecking && sportsExtrasDelay() == 0L) {
                        refreshSportsDestinations(snapshot, games, redZoneProfile, qualitySnapshot, favoriteSnapshot, hidden, replaySnapshot, selectedSourceId, sourceEpoch, epoch, now)
                        if (wantCoverage && (knownCoverage == null || now - knownCoverage.second !in 0..SPORTS_COVERAGE_MS) && sportsCoverageTask?.isDone != false) {
                            startSportsCoverage(snapshot, hidden, now)
                        }
                        refreshEventNames()
                    } else scheduleSportsExtrasWhenReady()
                    scheduleEpg()
                }
                if (sportsDirty || newer) { sportsDirty = false; scheduleSports() }
            }
        }
    }
    private fun refreshSportsDestinations(snapshot: Guide, games: List<SportsGame>, profile: GuideFilters, quality: Map<String, VideoInfo>, favorites: Set<String>, hidden: Map<String, Long>, replays: Map<String, Pair<Long, List<SportsReplay>>>, selectedId: String?, sourceEpoch: Int, epoch: Int, now: Long) {
        sportsDestinationTask?.cancel(true)
        val nfl = "NFL" in store.sportsLeagues && sportsLeagueFilter().let { it == null || "NFL" in it } && SportsDestinations.redZoneDay(now)
        sportsDestinationTask = sportsDestinationWorker.submit {
            val archiveChannels = Catchup.channels(snapshot).associateBy { it.id }
            val archiveDays = archiveChannels.values.maxOfOrNull { it.catchupDays } ?: 0
            val confirmed = games.filter { SportsReplays.eligible(it, archiveDays, now) }.mapNotNull { game ->
                val cached = SportsReplays.retained(replays["$selectedId:$sourceEpoch:${game.key}"]?.second.orEmpty(), archiveChannels, now)
                SportsReplays.best(cached, quality = quality, favorites = favorites)?.let { game.key to it }
            }.toMap()
            if (Thread.currentThread().isInterrupted) return@submit
            handler.post {
                if (!closed && generation == sourceEpoch && epoch == sportsEpoch && sportsVisible) {
                    val latest = confirmed.toMutableMap()
                    games.forEach { game ->
                        val ready = SportsReplays.retained(replayCache["$selectedId:$sourceEpoch:${game.key}"]?.second.orEmpty(), archiveChannels, System.currentTimeMillis())
                        SportsReplays.best(ready, quality, favorites)?.let { latest[game.key] = it }
                    }
                    sportsPanel.archiveWindowDays = archiveDays; sportsPanel.updateCardReplays(latest)
                    replayGames = games.filter { SportsReplays.eligible(it, archiveDays, now) }; syncReplayDiscovery()
                }
            }
            val redZone = if (nfl) redZoneLoader(snapshot, profile, quality, now).filter { (hidden[it.id] ?: 0) <= now } else emptyList()
            if (!Thread.currentThread().isInterrupted) handler.post { if (!closed && generation == sourceEpoch && epoch == sportsEpoch && sportsVisible) sportsPanel.updateRedZone(redZone, quality) }
        }
    }
    /**
     * Live now browses every chosen league at once (no league selected). Today and Calendar show one league,
     * the last one chosen, so its upcoming games and results stay readable.
     */
    private var eventNamesAt = 0L
    private var eventNamesTask: java.util.concurrent.Future<*>? = null
    @Volatile private var savedEventNames: EventChannelNames.Saved? = null
    private var savedEventNamesUsed = false
    /**
     * Once per run, the event channel names saved last time are used before the provider is asked again. Reading them
     * fresh took 25 seconds on an onn 4K Pro, and until then every card on an event channel kept looking.
     */
    private fun useSavedEventNames() {
        if (savedEventNamesUsed || guide.channels.isEmpty()) return
        val saved = savedEventNames ?: return
        savedEventNamesUsed = true; savedEventNames = null
        val changed = EventChannelNames.update(guide.channels, ::playlistId, saved.names)
        val age = System.currentTimeMillis() - saved.at
        if (age <= EventChannelNames.SAVED_CURRENT_MS) eventNamesKnown = true
        Diagnostics.sports("Event channel names saved ${age / 60000} min ago · ${saved.names.values.sumOf { it.size }} channels", keep = true)
        if (changed) { sportsStreamCache.clear(); sportsWarmAttempted.clear() }
    }
    /** The first reading of event channel names this session has finished (or there is nothing to read). */
    private var eventNamesKnown = false
    /**
     * While Live now is open, re-read the provider's event categories (Game Pass, PPV…) every 10 minutes, so channels
     * renamed for today's games are found without downloading the whole channel list.
     */
    private fun refreshEventNames() {
        useSavedEventNames()
        val now = android.os.SystemClock.elapsedRealtime()
        if (eventNamesAt != 0L && now - eventNamesAt < EventChannelNames.REFRESH_MS || eventNamesTask?.isDone == false) return
        val snapshot = guide; val owners = enabledSources().filter { it.kind == "xtream" }
        val legacy = if (::playlists.isInitialized) playlists.legacySource else source?.id.orEmpty()
        eventNamesAt = now
        if (owners.isEmpty()) { eventNamesKnown = true; return }
        // Categories for the chosen leagues and today's broadcasters (ESPN+, ACCNX…) are read first.
        val preferred = store.sportsLeagues.flatMap(EventChannelNames::leagueWords) + sportsWarmGames.flatMap { it.networks }
        // Cards do not wait for this: they search with the names already known and look again when fresh names arrive.
        eventNamesTask = eventNamesWorker.submit {
            val began = android.os.SystemClock.elapsedRealtime()
            fun done(note: String, fresh: Map<String, Map<String, String>> = emptyMap()) {
                Diagnostics.sports("Event channel names read in ${String.format(java.util.Locale.ROOT, "%.1f", (android.os.SystemClock.elapsedRealtime() - began) / 1000.0)} s · $note", keep = true)
                handler.post {
                    if (closed) return@post
                    eventNamesKnown = true; savedEventNamesUsed = true; savedEventNames = null
                    val changed = fresh.isNotEmpty() && EventChannelNames.update(guide.channels, ::playlistId, fresh)
                    if (fresh.isNotEmpty()) cacheWrites.execute { runCatching { store.write(EVENT_NAMES_FILE, EventChannelNames.Saved(System.currentTimeMillis(), fresh).json().toByteArray()) } }
                    // Every card looks again with the new names and keeps its last result meanwhile, in Sports or in the background.
                    if (changed) { sportsStreamCache.clear(); sportsWarmAttempted.clear() }
                    if (!started || !sportsVisible || !guideVisible) return@post
                    if (changed) scheduleSports()
                    else { sportsStreamSummaries.filterValues { it == SPORTS_CHECKING_NAMES }.keys.forEach(sportsWarmAttempted::remove); queueSportsPrefetch() }
                }
            }
            // Scanning every channel name (tens of thousands) froze the screen for 0.7 s when it ran on the screen thread.
            val wanted = owners.associateWith { owner ->
                EventChannelNames.eventGroups(snapshot.channels.filter { it.playlistId.ifBlank { legacy } == owner.id }, preferred)
            }.filterValues { it.isNotEmpty() }
            if (Thread.currentThread().isInterrupted) return@submit
            if (wanted.isEmpty()) { done("no event categories in this playlist"); return@submit }
            val fresh = wanted.mapNotNull { (owner, groups) -> runCatching { owner.id to EventChannelNames.fetch(owner, groups) }.getOrNull() }.toMap()
            if (Thread.currentThread().isInterrupted) return@submit
            done(if (fresh.isEmpty()) "the provider did not answer" else "${fresh.values.sumOf { it.size }} channels in ${wanted.values.sumOf { it.size }} categories", fresh)
        }
    }
    /** Live now and My teams show every chosen league at once; the other schedules show one league. */
    private fun spansLeagues(team: String?) = team == "live" || team == "followed"
    private fun ensureSportsLeague(): String? {
        if (sportsBrowseLeague != null && sportsBrowseLeague !in store.sportsLeagues) sportsBrowseLeague = null
        // Today may span every league; a date and the calendar list one league (or a mix).
        if (sportsBrowseLeague == null && !spansLeagues(sportsTeam) && sportsTeam != "today") sportsBrowseLeague = store.sportsLastLeague
        sportsPanel.setAvailableLeagues(store.sportsLeagues)
        sportsPanel.setLeagueFilter(sportsBrowseLeague)
        return sportsBrowseLeague
    }
    private fun selectSportsLeague(league: String) {
        if (league !in store.sportsLeagues) return
        if (league == sportsBrowseLeague && sportsMixLeagues.isEmpty() && !spansLeagues(sportsTeam)) {
            // OK on the chosen league again takes it off: Today then lists every league's games.
            if (sportsTeam == "today" && sportsCalendar?.opened != true) showAllLeaguesToday()
            return
        }
        // OK picks just this league; Hold OK builds a mix (see [toggleSportsLeague]).
        sportsMixLeagues = emptySet(); sportsPanel.setLeagueMix(emptySet())
        // Choosing a league from Live now or My teams shows that league's whole day: live, upcoming and results.
        val fromLive = sportsTeam == "live"
        if (spansLeagues(sportsTeam)) { sportsTeam = "today"; store.sportsTeam = "today" }
        // Browsing another league preserves the current stream's recovery plan.
        stopSportsPrefetch(); ++sportsMatchEpoch; sportsMatchTask?.cancel(true)
        sportsWarmGames = emptyList(); sportsWarmPriority = null; sportsUpgradeKeys = emptySet(); replayDiscovery?.pause()
        ++sportsEpoch; sportsTask?.cancel(true); sportsComputing = false; sportsDirty = false
        sportsBrowseLeague = league; store.sportsLastLeague = league
        sportsPanel.setLeagueFilter(league); scheduleSports()
        if (fromLive || league !in liveSports.leagues) checkLiveSports(force = true)
        refreshCalendarLeagues()
    }
    private fun showAllLeaguesToday() {
        Diagnostics.action("Sports leagues: every league")
        stopSportsPrefetch(); ++sportsMatchEpoch; sportsMatchTask?.cancel(true)
        sportsWarmGames = emptyList(); sportsWarmPriority = null; sportsUpgradeKeys = emptySet(); replayDiscovery?.pause()
        ++sportsEpoch; sportsTask?.cancel(true); sportsComputing = false; sportsDirty = false
        sportsBrowseLeague = null; sportsPanel.setLeagueFilter(null); scheduleSports()
        checkLiveSports(force = true)
    }
    /**
     * Hold OK on a league button adds it to the league on screen, so Today and the calendar list them together, or takes
     * it out again. From Live now or My teams, which already span every league, it picks the league as OK does.
     */
    private fun toggleSportsLeague(league: String) {
        val primary = sportsBrowseLeague
        if (league !in store.sportsLeagues || primary == null || spansLeagues(sportsTeam)) { selectSportsLeague(league); return }
        val shown = sportsLeagueFilter().orEmpty()
        val next = if (league in shown) shown - league else shown + league
        if (next.isEmpty()) return
        Diagnostics.action("Sports leagues: ${SportsLeagues.names(next)}")
        stopSportsPrefetch(); ++sportsMatchEpoch; sportsMatchTask?.cancel(true)
        ++sportsEpoch; sportsTask?.cancel(true); sportsComputing = false; sportsDirty = false
        // The first league of the mix stays the selected one (it keeps its place and Today's followed-team lead).
        val lead = if (primary in next) primary else SportsLeagues.all.first { it.id in next }.id
        sportsMixLeagues = next - lead
        if (lead != primary) { sportsBrowseLeague = lead; store.sportsLastLeague = lead; sportsPanel.setLeagueFilter(lead) }
        sportsPanel.setLeagueMix(sportsMixLeagues); scheduleSports()
        if (next.any { it !in liveSports.leagues }) checkLiveSports(force = true)
        refreshCalendarLeagues()
    }
    private fun refreshCalendarLeagues() {
        sportsCalendar?.takeIf { it.opened }?.let { calendar ->
            val leagues = calendarLeagues()
            calendar.setLeague(SportsLeagues.names(leagues)); sportsPanel.showCalendar(calendar, leagues); previewCalendarDate(calendar.activeDate, false); calendar.refill()
        }
    }
    private fun openOnboarding() {
        val panel = onboarding ?: OnboardingPanel(this, store, ::button, { sources.isNotEmpty() }, { prefill -> editSource(null, prefill) },
            { if (!closed) appearanceChanged() }) {
            store.onboarded = true
            onboarding?.let { root.removeView(it) }; onboarding = null
            showGuide(true); applyTheme()
            onboardingTune?.let { channel -> onboardingTune = null; if (!player.isPlaying) tune(channel) }
            (if (guide.channels.isEmpty()) navigationRail.findViewWithTag<View>("settings") else list)?.requestFocus()
        }.also { onboarding = it; root.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        root.bringChildToFront(panel); panel.open()
    }
    /** The calendar opens under the Sports bar (in place of the cards), listing one league: the one the bar marks. */
    private fun openSportsCalendar() {
        suspendSportsOverlay()
        nowPlaying.hide(immediate = true)
        // From full screen (the Sports overlay), Sports comes back first: the calendar sits in it.
        if (!guideVisible) showGuide(true)
        val panel = sportsCalendar ?: SportsCalendarPanel(this, ::button, { day ->
            sportsTeam = "date:$day"; store.sportsTeam = sportsTeam.orEmpty(); ensureSportsLeague(); sportsPanel.home()
            closeSportsCalendar(); sportsPanel.loading("Loading games for $day…"); checkLiveSports(force = true); scheduleSports()
        }, ::previewCalendarDate, ::selectCalendarGame, ::closeSportsCalendar).also {
            sportsCalendar = it; it.scorePresentation = ::presentScore; it.up = sportsPanel::focusDateButton; it.monthShown = ::fillCalendarMonth
            sportsPanel.calendarFocus = it::focusDay
        }
        if (calendarSchedule == null) calendarSchedule = SportsCalendarLoader(store, { day, leagues -> calendarSportsLoader(day, leagues) }) { day, snapshot, loading, failed ->
            if (started && sportsCalendar?.opened == true && sportsCalendar?.activeDate == day) {
                calendarSnapshot = snapshot; rememberScores(snapshot)
                sportsCalendar?.submit(day, calendarGames(snapshot, day), loading, failed, spoilers())
            }
        }
        if (panel.opened) { panel.focusDay(); return }
        val leagues = calendarLeagues()
        panel.setLeague(SportsLeagues.names(leagues)); sportsPanel.showCalendar(panel, leagues)
        remoteHint.isVisible = false // The calendar provides its own key hints in place of the card actions.
        panel.open(SportsSchedule.selectedDate(sportsTeam) ?: java.time.LocalDate.now()); syncScoreStrip(); keepCalendarClear()
    }
    private fun calendarLeagues(): Set<String> { ensureSportsLeague(); return sportsLeagueFilter() ?: setOf(store.sportsLastLeague) }
    /** With the playing game in the small preview, the calendar keeps its controls and games out from under it. */
    private fun keepCalendarClear() {
        val calendar = sportsCalendar?.takeIf { it.opened } ?: return
        calendar.post {
            val preview = video.isShown && video.layoutParams.width > 0
            calendar.keepClearOf(if (!preview) null else android.graphics.Rect().also { area ->
                video.getGlobalVisibleRect(area); val at = IntArray(2); calendar.getLocationInWindow(at); area.offset(-at[0], -at[1])
            })
        }
    }
    private fun calendarGames(snapshot: LiveSportsSnapshot, day: java.time.LocalDate): List<SportsGame> =
        calendarFilter()(snapshot, day)
    /**
     * The calendar's game list for a day, with the settings read once (on the screen thread): the month fill builds every
     * day's list on its loading thread.
     */
    private fun calendarFilter(): (LiveSportsSnapshot, java.time.LocalDate) -> List<SportsGame> {
        val shownLeagues = sportsLeagueFilter() ?: setOf(store.sportsLastLeague)
        val leagues = store.sportsLeagues; val followed = if (store.sportsFollowedOnly) store.followedTeams else null
        return { snapshot, day -> SportsSchedule.games(snapshot, Guide.EMPTY, "date:$day", emptySet(), System.currentTimeMillis(), matchChannels = false)
            .filter { it.leagueId in leagues && it.leagueId in shownLeagues && (followed == null || it.teams.any { team -> team.id in followed }) } }
    }
    /** Loads every day of the month on screen in the background, so each shows its game count (issue #16). */
    private fun fillCalendarMonth(days: List<java.time.LocalDate>) {
        val calendar = sportsCalendar ?: return; val schedule = calendarSchedule ?: return
        val leagues = calendarLeagues(); if (leagues.isEmpty()) return
        val games = calendarFilter()
        calendar.fillStarted(days.size)
        schedule.prefetch(days, calendar.activeDate, leagues, { day, snapshot -> games(snapshot, day).size }) { counts, done, total, missing ->
            if (started && sportsCalendar?.opened == true) sportsCalendar?.setCounts(counts, done, total, missing)
        }
    }
    private fun previewCalendarDate(day: java.time.LocalDate, force: Boolean) { calendarSchedule?.request(day, calendarLeagues(), liveSports, force) }
    private fun selectCalendarGame(day: java.time.LocalDate, game: SportsGame) {
        sportsTeam = "date:$day"; store.sportsTeam = sportsTeam.orEmpty(); ensureSportsLeague()
        ++sportsEpoch; sportsTask?.cancel(true); sportsComputing = false; sportsDirty = false
        handler.removeCallbacks(renderSports); sportsRenderPending = false
        liveSports = calendarSnapshot; liveSportsDay = day
        sportsPanel.setLeagues(sportsLeagueFilter() ?: store.sportsLeagues)
        sportsPanel.submit(calendarGames(calendarSnapshot, day), store.followedTeams, sportsTeam, "Games · ${day}", false)
        closeSportsCalendar(); showGameInfo(game); sportsPanel.openGameActions(game)
    }
    private fun closeSportsCalendar() {
        dropSportsCalendar()
        if (!guideVisible) showGuide(true)
        sportsPanel.focusDateButton()
    }
    private fun dropSportsCalendar() { calendarSchedule?.cancel(); calendarSchedule?.stopPrefetch(); sportsCalendar?.visibility = View.GONE; sportsPanel.hideCalendar(); remoteHint.isVisible = true }
    /** The cog in Sports: Settings at its Sports page. Closing it returns to Sports, with the cursor on the cog. */
    private fun sportsSettings() {
        closeDetails(); openSettings(); settingsFromSports = settingsReturnGuide && sportsVisible
        settingsPanel?.selectSetting("Sports")
    }
    private fun openSportsQuality() { sportsSettings(); renderSettingsPage("Stream quality"); settingsPanel?.focusContent() }
    private fun delayLabel(seconds: Int) = if (seconds == 0) "Off" else "$seconds seconds"
    private fun spoilers() = SportsSpoilers(store.hideCompletedScores, store.hideLiveScores)
    // The games bar and calendar pick up the change on their next refresh (the bar's preferences key includes it).
    private fun spoilersChanged() { sportsPanel.setSpoilers(spoilers()); updateScoreStrip() }
    private fun renderScoreDelay(panel: SettingsPanel, channel: Channel? = null) {
        fun chosen() = channel?.let { store.channelScoreDelay(scoreDelayKey(it)) } ?: store.sportsScoreDelay
        panel.page(if (channel == null) "Sports score delay" else "Score delay · ${channel.name}", "Delay scoreboard scores and game clocks to match your stream. Cards, hero, calendar and Sports overlay use the same delay. A new delay may need time to collect scores; game reminders and video playback keep their timing.")
        fun choose(seconds: Int) {
            if (channel == null) store.sportsScoreDelay = seconds else store.setChannelScoreDelay(scoreDelayKey(channel), seconds)
            scoreDelayChanged()
        }
        if (channel == null) {
            current?.let { playing -> panel.link("Current channel", "A delay for ${playing.name} only", value = { store.channelScoreDelay(scoreDelayKey(playing))?.let(::delayLabel) ?: "Uses default" }) { renderScoreDelay(panel, playing); panel.focusContent() } }
            panel.heading("Default for all games")
        } else {
            panel.onDetailBack { renderSettingsPage("Score delay"); panel.focusOption("Current channel") }
            panel.pick("Use default delay", "The default is ${delayLabel(store.sportsScoreDelay).lowercase()}.", { store.channelScoreDelay(scoreDelayKey(channel)) == null }) { store.setChannelScoreDelay(scoreDelayKey(channel), null); scoreDelayChanged() }
        }
        listOf(0, 15, 30, 45, 60, 90, 120, 180, 300).forEach { seconds ->
            panel.pick(delayLabel(seconds), if (seconds == 0) "Scores show as soon as they arrive." else "", { chosen() == seconds && (channel == null || store.channelScoreDelay(scoreDelayKey(channel)) != null) }) { choose(seconds) }
        }
        panel.heading("Fine tune")
        panel.action("−5 seconds", value = { delayLabel(chosen()) }) { choose((chosen() - 5).coerceAtLeast(0)) }
        panel.action("+5 seconds", value = { delayLabel(chosen()) }) { choose((chosen() + 5).coerceAtMost(SportsScoreDelay.MAX_SECONDS)) }
    }
    private fun hideAfterLabel(seconds: Int) = when (seconds) { 0 -> "Never"; 60 -> "1 minute"; else -> "$seconds seconds" }
    /** Every Sports setting on one page, under headings; the cog in Sports and Settings › Sports open this same page (owner, 2026-12-02). */
    private fun renderSportsSettings(panel: SettingsPanel) {
        panel.page("Sports", "Leagues, teams, scores and how games play. The cog in Sports opens this same page.")
        // Opened by the cog, Back goes straight back to Sports.
        if (settingsFromSports) panel.onDetailBack(::closeSettings)
        fun open(title: String, help: String, value: () -> String = { "" }) = panel.link(title, help, value = value) { renderSettingsPage(title); panel.focusContent() }
        panel.heading("Leagues and teams")
        open("Leagues", "The leagues shown in Sports. NFL RedZone appears whenever NFL is on; its availability follows your playlist provider.", { "${store.sportsLeagues.size} on" })
        open("Your teams", "Follow teams in each league.", { if (store.followedTeams.isEmpty()) "None yet" else "${store.followedTeams.size} followed" })
        panel.toggle("Show only my teams", "Sports shows games with a team you follow.", { store.sportsFollowedOnly }) { store.sportsFollowedOnly = !store.sportsFollowedOnly; sportsPreferencesChanged = true }
        panel.heading("Watching")
        panel.toggle("Play best stream on selection", "OK on a live game plays the highest-resolution matching stream. Known FPS breaks resolution ties. Failed starts can try another match, up to three attempts. Upcoming and completed games keep their reminder and replay options.", { store.sportsAutoPlay }) { store.sportsAutoPlay = !store.sportsAutoPlay }
        open("Stream quality", "Frame rates to prefer among streams at the same resolution.")
        open("Sports stream recovery", "Switch to another confirmed feed when a game keeps buffering.", { if (store.sportsAutoFailover) "After ${store.sportsFailoverSeconds} s" else "Off" })
        panel.heading("Scores")
        panel.toggle("Hide completed-game scores", "Finished games keep their score hidden until you choose to see it.", { store.hideCompletedScores }) { store.hideCompletedScores = !store.hideCompletedScores; spoilersChanged() }
        panel.toggle("Hide live scores", "Games in progress show their clock but not the score.", { store.hideLiveScores }) { store.hideLiveScores = !store.hideLiveScores; spoilersChanged() }
        open("Score delay", "Match scores to your stream, for all games or only the current channel.", { delayLabel(store.sportsScoreDelay) })
        panel.heading("Games bar")
        panel.toggle("Show sports overlay", "Keeps the games bar on screen while you watch, until you close it. When off, open it from OK → Sports overlay, or hold Down (Hold Up if it sits at the top; during a game either arrow). Left/Right browse games, OK watches one, Back closes it.", { store.scoreOverlayPinned }) { store.scoreOverlayPinned = !store.scoreOverlayPinned; syncScoreStrip() }
        open("Overlay position", "The edge of the screen the games bar sits on.", { store.scoreOverlayPosition })
        open("Hide after", "How long the games bar stays without a button press.", { hideAfterLabel(store.gamesBarHideSeconds) })
        panel.heading("Reminders and reset")
        open("Saved reminders", "Game reminders you have set.", { if (reminders.events.isEmpty()) "None" else "${reminders.events.size}" })
        panel.link("Reset Sports settings", "Clear teams and reminders, choose leagues again and restore Sports defaults.") { confirmSportsReset() }
    }
    private fun renderLeagues(panel: SettingsPanel) {
        panel.page("Your leagues", "Choose the leagues shown in Sports. Changes save automatically.")
        // The main leagues; the 0.61.0 additions are each turned on below, so a slow box never loads every scoreboard at once.
        panel.action("Main leagues", "Use NFL, MLB, NBA, NHL, soccer's big three, UFC, PFL and college.", { if (store.sportsLeagues == SportsLeagues.standard) "In use" else "" }) { store.sportsLeagues = SportsLeagues.standard; sportsPreferencesChanged = true }
        SportsLeagues.all.forEach { league -> panel.toggle(league.name, when (league.path.substringBefore('/')) { "racing" -> "Racing · race weekends"; "golf" -> "Golf · tournaments and leaders"; "tennis" -> "Tennis · tournaments"; else -> "" }, { league.id in store.sportsLeagues }) {
            val chosen = store.sportsLeagues.toMutableSet(); if (!chosen.add(league.id)) chosen.remove(league.id)
            if (chosen.isEmpty()) toast("Keep at least one league selected") else {
                store.sportsLeagues = chosen; sportsPreferencesChanged = true
                if (sportsBrowseLeague !in chosen) sportsBrowseLeague = null
                if (sportsTeam?.startsWith("league:") == true && sportsTeam?.removePrefix("league:") !in chosen) sportsTeam = "today"
            }
        } }
    }
    private fun renderTeamLeagues(panel: SettingsPanel) {
        panel.page("Your teams", "Choose a league, then the teams you follow in it.")
        // The leagues shown in Sports come first.
        SportsLeagues.all.filter { !it.events }.sortedBy { it.id !in store.sportsLeagues }.forEach { league ->
            val teams = SportsCatalog.teams.filter { league.id in it.competitions }
            panel.link(league.name, value = { teams.count { it.id in store.followedTeams }.let { if (it == 0) "" else "$it followed" } }) { renderLeagueTeams(panel, league); panel.focusContent() }
        }
    }
    private fun renderLeagueTeams(panel: SettingsPanel, league: SportsLeague) {
        val teams = SportsCatalog.teams.filter { league.id in it.competitions }.sortedBy { it.name }
        panel.page("${league.name} teams", "Choose your teams. Changes save automatically.")
        panel.onDetailBack { renderSettingsPage("Your teams"); panel.focusOption(league.name) }
        panel.choices(teams.map { it.name }, { teams[it].id in store.followedTeams }) { index ->
            val chosen = store.followedTeams.toMutableSet(); if (!chosen.add(teams[index].id)) chosen.remove(teams[index].id)
            store.followedTeams = chosen; sportsPreferencesChanged = true
        }
    }
    private fun renderReminders(panel: SettingsPanel) {
        panel.page("Saved reminders", "Choose an upcoming game in Sports to set a reminder.")
        if (reminders.events.isEmpty()) panel.note("No reminders saved.")
        reminders.events.forEach { event ->
            val name = event.teams.mapNotNull { SportsCatalog.byId[it]?.name }.joinToString(" vs ")
            panel.action("Remove · $name", caption = GuideClock.sportsDate(event.start)) { reminders.remove("${event.league}:${event.id}"); saveGameReminders(); renderSettingsPage("Saved reminders"); panel.focusContent() }
        }
    }
    private fun confirmSportsReset() {
        val panel = settingsPanel ?: return
        panel.page("Reset Sports settings?", "This clears followed teams and saved reminders, returns to the main leagues, turns off My teams only and automatic playback, resets this playlist’s stream quality, hides completed scores and shows live ones. Sports will open on Today.")
        panel.onDetailBack { panel.refresh("Reset Sports settings") }
        panel.action("Cancel") { panel.refresh("Reset Sports settings") }
        panel.action("Reset Sports") {
            store.scoreOverlayPinned = false; store.scoreOverlayPosition = "Bottom"; scoreStripOpen = false; cancelScoreTune(); scoreStrip.suspend()
            store.followedTeams = emptySet(); store.sportsLeagues = SportsLeagues.standard; store.sportsFollowedOnly = false; store.sportsAutoPlay = true; store.hideCompletedScores = true; store.hideLiveScores = false; store.sportsTeam = "today"; store.resetScoreDelays(); scoreDelayChanged()
            saveSportsFilters(GuideFilters())
            store.resetSportsLeagues(); sportsBrowseLeague = null
            sportsTeam = "today"; reminders = GameReminders(); saveGameReminders(); reminderPending = null; dismissGameReminder()
            sportsPanel.setSpoilers(spoilers()); sportsPanel.resetLeagueBrowse(); sportsPanel.home(); sportsPreferencesChanged = true
            panel.refresh("Reset Sports settings"); toast("Sports settings reset")
        }
        panel.focusOption("Cancel")
    }
    /** Every way out of Settings: Sports picks up what changed in its settings. */
    private fun hideSettings() {
        settingsPanel?.visibility = View.GONE; settingsFromSports = false
        if (sportsPreferencesChanged) { sportsPreferencesChanged = false; ensureSportsLeague(); liveSportsAttempt = 0; checkLiveSports(force = true); scheduleSports() }
    }
    private fun showGameInfo(game: SportsGame) {
        if (redZoneAutoPending && !sportsPanel.redZoneFocused) { redZoneAutoPending = false; ++sportsMatchEpoch; sportsMatchTask?.cancel(true); sportsPanel.finishTuning() }
        selectedGame = game; syncReplayDiscovery(); channelInfo.text = game.title
        renderGameInfo(game)
        sportsChannels = emptyList()
        if (game.live(System.currentTimeMillis()) && sportsVisible && guideVisible && !sportsPanel.watching) { sportsWarmPriority = game; queueSportsPrefetch() }
    }
    private fun renderGameInfo(game: SportsGame) {
        programmeInfo.text = "${sportsPanel.scoreText(game)}\n${SportsLeagues.label(game)} · ${sportsPanel.statusText(game)}\n" +
            game.networks.joinToString(" · ").ifBlank { "Broadcaster to be announced" } + "\n" +
            (if (game.broadcasts.isNotEmpty() || game.titleMatches.isNotEmpty()) "${game.broadcasts.size + game.titleMatches.size} EPG/title matches · OK Choose channel" else if (game.candidates.isNotEmpty()) "${game.candidates.size} possible network channels · OK Review" else "Channel not matched yet")
    }
    private fun coverageChoices(item: SportsCoverage) = item.channels.filter { allowed(it) && !unavailable.contains(it.id, System.currentTimeMillis()) }
        .sortedWith(SportsStreams.preferenceComparator(sportsStreamFilters(), videoInfo))
    /** OK on a guide event card plays its best channel; with none playable, it lists the channels instead. */
    private fun playCoverage(item: SportsCoverage) {
        val best = coverageChoices(item).firstOrNull() ?: return sportsPanel.showCoverageStreams(item, emptyList()) { channelLabel(it) }
        sportsResults = null; tune(best); showGuide(false)
    }
    private fun playRedZone(channels: List<Channel>): Boolean {
        val choices = channels.filter { allowed(it) && !unavailable.contains(it.id, System.currentTimeMillis()) }
            .sortedWith(SportsStreams.preferenceComparator(sportsStreamFilters(), videoInfo))
        val best = choices.firstOrNull() ?: return false
        redZoneAutoPending = false; sportsPanel.finishTuning()
        tune(best); watchingRedZone = true; showGuide(false); return true
    }
    private fun findRedZone(autoPlay: Boolean) {
        sportsResults = null
        redZoneAutoPending = autoPlay
        val snapshot = guide; val sourceEpoch = generation; val quality = videoInfo.toMap(); val profile = sportsStreamFilters(); val selected = source; val hidden = unavailable.snapshot()
        sportsMatchTask?.cancel(true); val epoch = ++sportsMatchEpoch
        if (autoPlay) {
            redZoneCache.peek(snapshot, profile, quality, System.currentTimeMillis())?.filter { (hidden[it.id] ?: 0) <= System.currentTimeMillis() && allowed(it) }?.takeIf { it.isNotEmpty() }?.let { playRedZone(it); return }
            sportsPanel.tuningRedZone("Finding the best RedZone feed… · Back cancels")
        } else sportsPanel.matchingRedZone()
        sportsMatchTask = sportsMatchWorker.submit {
            val now = System.currentTimeMillis()
            var evidence = snapshot
            val warmed = linkedMapOf<String, List<Programme>>()
            val archiveDays = mutableMapOf<String, Int>()
            val direct = redZoneCache.named(snapshot, profile, quality).filter { (hidden[it.id] ?: 0) <= now }
            if (direct.isNotEmpty()) handler.post {
                if (!closed && started && sourceEpoch == generation && epoch == sportsMatchEpoch && sportsVisible && (!autoPlay || redZoneAutoPending && sportsPanel.redZoneFocused)) {
                    sportsPanel.updateRedZone(direct, quality)
                    if (!autoPlay) sportsPanel.showRedZoneStreams(direct, checking = true) { channelLabel(it) + " · " + it.qualityLabel(videoInfo[it.id]) }
                }
            }
            val known = redZoneLoader(snapshot, profile, quality, now).filter { (hidden[it.id] ?: 0) <= now }
            // OK on the card plays the best feed already known at once. Asking provider guides for a sharper feed took
            // several seconds on a TV, during which the click seemed to do nothing.
            if (autoPlay && (known.isNotEmpty() || direct.isNotEmpty())) {
                handler.post {
                    if (!closed && started && sourceEpoch == generation && epoch == sportsMatchEpoch && sportsVisible && redZoneAutoPending && sportsPanel.redZoneFocused) {
                        val choices = (known + direct).distinctBy { it.id }
                        sportsPanel.updateRedZone(choices, quality)
                        if (!playRedZone(choices)) { redZoneAutoPending = false; sportsPanel.finishTuning(); sportsPanel.matchingRedZone(); sportsPanel.showRedZoneStreams(choices) { channelLabel(it) + " · " + it.qualityLabel(videoInfo[it.id]) } }
                    }
                }
                return@submit
            }
            if (known.isNotEmpty()) handler.post {
                if (!closed && started && sourceEpoch == generation && epoch == sportsMatchEpoch && sportsVisible && (!autoPlay || redZoneAutoPending && sportsPanel.redZoneFocused)) {
                    sportsPanel.updateRedZone(known, quality)
                    if (!autoPlay) sportsPanel.showRedZoneStreams(known, checking = true) { channelLabel(it) + " · " + it.qualityLabel(videoInfo[it.id]) }
                }
            }
            val height = known.maxOfOrNull { it.quality(quality[it.id])?.height ?: 0 } ?: 0
            val targets = SportsDestinations.guideTargets(snapshot, quality, now) { channel ->
                owner(channel)?.let { provider -> provider.enabled && providerEpgFor(provider, channel, now, snapshot) } == true && (height == 0 || (channel.quality(quality[channel.id])?.height ?: 0) > height)
            }
            if (targets.isNotEmpty() && selected != null) {
                val highest = targets.maxOfOrNull { it.quality(quality[it.id])?.height ?: 0 } ?: 0
                val keys = targets.map(snapshot::key).toSet()
                snapshot.channels.forEach { channel -> val key = snapshot.key(channel); if (key in keys) archiveDays[key] = maxOf(archiveDays[key] ?: 0, channel.catchupDays) }
                val replies = SportsCoverageLookup.load(targets, sportsLookupWorkers,
                    get = { channel, timeout -> XtreamEpg.load(owner(channel) ?: selected, channel, 6, timeout) },
                    confirmed = { channel, entries -> (channel.quality(quality[channel.id])?.height ?: 0) >= highest && SportsDestinations.redZone(Guide(listOf(channel), mapOf(snapshot.key(channel) to entries)), profile, quality, now).isNotEmpty() })
                replies.forEach { (channel, entries) ->
                    val key = snapshot.key(channel); archiveDays[key] = maxOf(archiveDays[key] ?: 0, channel.catchupDays)
                    warmed[key] = GuideHistory.merge(snapshot.programmes[key].orEmpty(), entries, archiveDays.getValue(key), now)
                }
                if (warmed.isNotEmpty()) evidence = snapshot.copy(programmes = snapshot.programmes + warmed)
            }
            val channels = (if (warmed.isEmpty()) known else redZoneLoader(evidence, profile, quality, now)).filter { (hidden[it.id] ?: 0) <= now }
            handler.post { if (!closed && started && sourceEpoch == generation && epoch == sportsMatchEpoch && sportsVisible && (!autoPlay || redZoneAutoPending && sportsPanel.redZoneFocused)) {
                if (warmed.isNotEmpty()) { guide = guide.copy(programmes = guide.programmes + warmed.mapValues { (key, entries) -> GuideHistory.merge(guide.programmes[key].orEmpty(), entries, archiveDays[key] ?: 0, now) }); cancelEpgSave(); handler.postDelayed(cacheEpg, 30000) }
                sportsChannels = channels.take(4)
                sportsPanel.updateRedZone(channels, quality)
                redZoneAutoPending = false; sportsPanel.finishTuning()
                if (autoPlay && playRedZone(channels)) return@post
                if (autoPlay) sportsPanel.matchingRedZone()
                sportsPanel.showRedZoneStreams(channels) { channelLabel(it) + " · " + it.qualityLabel(videoInfo[it.id]) }
            } }
        }
    }
    private fun rememberSportsReplays(game: SportsGame, choices: List<SportsReplay>) {
        val selected = source ?: return
        if (choices.isEmpty()) return
        val key = "${selected.id}:$generation:${game.key}"
        if (replayCache[key]?.second == choices) return
        val now = System.currentTimeMillis()
        replayCache[key] = now to choices
        while (replayCache.size > 256) replayCache.remove(replayCache.keys.first())
        val prefix = "${selected.id}:$generation:"
        val saved = replayCache.filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }.mapValues { it.value.second }
        cacheWrites.execute { runCatching {
            if (store.sources().any { it == selected }) store.write("sports-replays-${selected.id}.enc", SportsReplayHistory.encode(saved, now))
        } }
    }
    private fun findSportsReplay(game: SportsGame) {
        stopSportsPrefetch(); clearSportsPlayback()
        val selected = source ?: run { toast("Add a playlist to find replays"); return }
        pendingSportsTune = null; sportsMatchTask?.cancel(true)
        val snapshot = guide; val sourceEpoch = generation; val epoch = ++sportsMatchEpoch; val favoriteSnapshot = favorites; val quality = videoInfo.toMap()
        showGameInfo(game); sportsPanel.matching(game)
        val key = "${selected.id}:$sourceEpoch:${game.key}"
        val now = System.currentTimeMillis()
        val saved = SportsReplays.retained(replayCache[key]?.second.orEmpty(), snapshot.channels.associateBy { it.id }, now)
        if (saved.isNotEmpty()) { sportsPanel.showReplays(game, saved); return }
        val savedArchives = replayDiscovery?.cachedListings(selected, sourceEpoch).orEmpty()
        sportsMatchTask = sportsMatchWorker.submit {
            val listings = savedArchives.toMutableMap()
            var choices = SportsReplays.rank(SportsReplays.find(game, snapshot, System.currentTimeMillis()) + SportsReplays.findListings(game, snapshot, listings, System.currentTimeMillis()))
            if (choices.isEmpty() && enabledSources().any { it.kind == "xtream" } && !Thread.currentThread().isInterrupted) {
                val known = liveFeeds(selected.id, sourceEpoch, game)
                val targets = SportsReplays.candidates(game, snapshot, favoriteSnapshot, System.currentTimeMillis(), limit = Importers.MAX_CHANNELS, knownFeeds = known, leads = liveLeads(selected.id, sourceEpoch, game)).filter { it.id !in listings && owner(it)?.kind == "xtream" }.take(8)
                val requests = targets.associateWith { channel -> sportsLookupWorkers.submit<List<Programme>> { Catchup.load(owner(channel) ?: selected, channel, 1200) } }
                val deadline = System.nanoTime() + 4_000_000_000L
                try {
                    requests.entries.forEachIndexed { index, (channel, task) ->
                        if (Thread.currentThread().isInterrupted) return@submit
                        val left = deadline - System.nanoTime()
                        if (left > 0 || task.isDone) runCatching { task.get(maxOf(1L, left), java.util.concurrent.TimeUnit.NANOSECONDS) }.getOrNull()?.let { listings[channel.id] = it }
                        handler.post { if (!closed && started && epoch == sportsMatchEpoch && sportsVisible) sportsPanel.matchingProgress(game, SportsPanel.CHECKING_ARCHIVES, index + 1, targets.size) }
                    }
                } finally { requests.values.forEach { it.cancel(true) } }
                choices = SportsReplays.findListings(game, snapshot, listings, System.currentTimeMillis())
            }
            if (choices.isEmpty() && !Thread.currentThread().isInterrupted) {
                // No listing shows the game: a stream that carried it live, with catch-up, plays it by the game's own times.
                val feeds = liveFeeds(selected.id, sourceEpoch, game)
                choices = SportsReplays.fromFeeds(game, snapshot.channels, feeds, { listings[it.id] ?: snapshot.programmes[snapshot.key(it)].orEmpty() }, sportsFinishedAt[game.key], System.currentTimeMillis())
                Diagnostics.action("Replay: ${game.title} · ${feeds.size} live streams known · ${choices.size} with catch-up by game times")
            }
            val result = SportsReplays.rank(choices, quality, favoriteSnapshot)
            handler.post {
                if (closed || !started || generation != sourceEpoch || source?.id != selected.id || epoch != sportsMatchEpoch || !sportsVisible || !sportsPanel.showingStreams(game)) return@post
                replayDiscovery?.remember(selected, sourceEpoch, snapshot, listings)
                rememberSportsReplays(game, result)
                sportsPanel.showReplays(game, result)
                scheduleSports()
            }
        }
    }
    private fun playSportsReplay(replay: SportsReplay) {
        val selected = owner(replay.channel) ?: return
        val game = selectedGame?.takeIf { it.state == "post" } ?: return
        if (guide.channels.none { it.id == replay.channel.id && it.url == replay.channel.url }) { toast("Playlist changed · find this replay again"); return }
        val now = System.currentTimeMillis()
        val window = SportsReplays.extend(game, replay, guide.programmes[guide.key(replay.channel)].orEmpty(), now)
        val item = window.item(game, selected.allowHttp, now, sportsFinishedAt[game.key]) ?: run { toast("This replay has expired or is unavailable"); findSportsReplay(game); return }
        if (::multiview.isInitialized) multiview.close()
        library.dismiss(); playOnDemand(item.copy(playlistId = selected.id), 0); sportsReplayGame = game
    }
    private fun returnToSportsReplay() {
        if (sportsReplayGame == null) return
        returnToLive(); switchMode(true); sportsPanel.back(); sportsPanel.focusGames()
    }
    private fun stopSportsPrefetch(clear: Boolean = false) {
        ++sportsWarmEpoch; handler.removeCallbacks(warmSportsStreams); sportsWarmTask?.cancel(true); sportsWarmTask = null
        sportsWarmActive.forEach { key ->
            sportsWarmAttempted.remove(key)
            if (sportsStreamSummaries[key]?.startsWith("Finding stream") == true) sportsStreamSummaries[key] = "Select to find stream"
        }
        sportsWarmActive = emptySet(); sportsWarmPending = false
        sportsStreamSummaries.replaceAll { _, value -> if (value.startsWith("Finding stream")) "Select to find stream" else value }
        if (clear) { sportsStreamCache.clear(); sportsWarmAttempted.clear(); sportsWarmGames = emptyList(); sportsWarmPriority = null; sportsStreamSummaries.clear(); if (::sportsPanel.isInitialized) sportsPanel.updateStreamSummaries(emptyMap()) }
        else if (::sportsPanel.isInitialized) sportsPanel.updateStreamSummaries(sportsStreamSummaries)
    }
    private fun queueSportsPrefetch(games: List<SportsGame>? = null) {
        if (games != null) {
            val now = System.currentTimeMillis()
            sportsWarmGames = games.filter { it.live(now) }
            sportsStreamSummaries.keys.retainAll(sportsWarmGames.map { it.key }.toSet() + listOfNotNull(sportsWarmPriority?.key))
        }
        if (!started || closed || !sportsVisible || !guideVisible || sportsPanel.watching) return
        sportsUpgradeKeys = sportsPanel.visibleGameKeys() + listOfNotNull(sportsWarmPriority?.key)
        // A remote focus callback only records intent. Cache validation and ranking
        // must never hold up the UI, even when a large EPG changed underneath it.
        sportsWarmGames.forEach { sportsStreamSummaries.putIfAbsent(it.key, "Select to find stream") }
        if (games != null) sportsPanel.updateStreamSummaries(sportsStreamSummaries)
        sportsWarmPending = true
        handler.removeCallbacks(warmSportsStreams); handler.postDelayed(warmSportsStreams, 300)
    }
    /** A card that has not shown a search result yet. */
    private fun unsearchedSummary(summary: String?) = summary == null || summary == "Select to find stream" || summary.startsWith("Finding stream")
    private var sportsWarmNoted = emptySet<String>()
    /** What the first card search of this Sports visit waited for, for the performance report. */
    private val sportsWarmWaits = linkedSetOf<String>()
    private var sportsWarmStarted = false
    /** Once per slate, the report says when every live card has looked for its streams. */
    private fun noteSportsWarmDone() {
        val live = sportsWarmGames.mapTo(hashSetOf()) { it.key }
        if (live.isEmpty() || live == sportsWarmNoted || live.any { unsearchedSummary(sportsStreamSummaries[it]) || sportsStreamSummaries[it] == SPORTS_CHECKING_NAMES }) return
        sportsWarmNoted = live
        val named = live.count { key -> sportsStreamSummaries[key]?.let { !it.startsWith("No stream") && !it.startsWith("Select to") } == true }
        Diagnostics.sports("Every live card has looked for streams · ${live.size} games · $named found one", keep = true)
    }
    private fun sportsStreamSummary(match: SportsStreamCache.Match, snapshot: Guide, profile: GuideFilters,
        quality: Map<String, VideoInfo>, hidden: Map<String, Long>, now: Long, namesPending: Boolean = false): String {
        val summary = sportsStreamSummaryNow(match, snapshot, profile, quality, hidden, now)
        // Saying "No stream names this game" before the provider's event channels are known would claim a miss too early.
        return if (namesPending && summary.startsWith("No stream names")) SPORTS_CHECKING_NAMES else summary
    }
    private fun sportsStreamSummaryNow(match: SportsStreamCache.Match, snapshot: Guide, profile: GuideFilters,
        quality: Map<String, VideoInfo>, hidden: Map<String, Long>, now: Long): String {
        val evidence = if (match.warmed.isEmpty()) snapshot else snapshot.copy(programmes = object : AbstractMap<String, List<Programme>>() {
            override fun get(key: String) = match.warmed[key] ?: snapshot.programmes[key]
            override val entries: Set<Map.Entry<String, List<Programme>>> get() = (snapshot.programmes + match.warmed).entries
        })
        val available: (Channel) -> Boolean = { (hidden[it.id] ?: 0) <= now }
        if (match.game.live(now)) {
            val choices = SportsStreams.automaticChoices(match.game, profile, quality, evidence, now, available)
            streamHealth.order(choices, quality, android.os.SystemClock.elapsedRealtime()).firstOrNull()?.let { return channelLabel(it) + it.qualityTag(quality[it.id]).takeIf { tag -> tag.isNotEmpty() }?.let { tag -> "  ·  $tag" }.orEmpty() }
        }
        return SportsStreams.cardSummary(match.game, profile, quality, evidence, now) { match.game.state == "pre" || available(it) }
    }
    private var sportsBackgroundTask: java.util.concurrent.Future<*>? = null
    private var sportsBackgroundEpoch = 0
    private var sportsBackgroundNotBefore = 0L
    /** One background pass, from the first game it looks up to the moment every live card has looked, for the report. */
    private class SportsBackgroundPass(val began: Long) { var looks = 0; var searchMs = 0L; var indexed = 0; var soon = 0 }
    private var sportsBackgroundPass: SportsBackgroundPass? = null
    private fun stopSportsBackground() {
        ++sportsBackgroundEpoch; sportsBackgroundTask?.cancel(true); sportsBackgroundTask = null; sportsBackgroundIndexWanted = false
    }
    /**
     * While Sports is closed, live games in your leagues look for their streams in the background, so opening Sports finds
     * the cards ready. One game at a time at background priority, with the same waits as other idle work: no movie or
     * multiview, no channel starting or rebuffering, nothing within three seconds of a key. A game's channel does not change
     * during it, so a found stream is kept until the game ends; a game nothing names is looked at again every five minutes.
     */
    private fun warmSportsWhileIdle() {
        if (!started || closed || !store.sportsLeaguesChosen || sportsVisible && guideVisible || !::player.isInitialized) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < sportsBackgroundNotBefore || sportsBackgroundTask?.isDone == false || sportsWarmTask?.isDone == false || sportsMatchTask?.isDone == false) return
        if (details.isVisible || settingsPanel?.opened == true || playbackLoading.isVisible || loadingPanel.isVisible || player.playbackState == Player.STATE_BUFFERING ||
            enabledSources().any { PlaylistRefresh.running(it.id) } || !bulkRefreshReady()) return
        val selected = source ?: return
        val snapshot = guide
        if (snapshot.channels.isEmpty() || liveSportsChecking) return
        val wall = System.currentTimeMillis(); val scores = liveSports
        // Scores every three minutes while a game is live or about to start, every minute around a game's start time (games
        // that tip off on the hour are then looked up before Sports opens), and every half hour otherwise.
        val active = scores.events.any { it.state == "in" || it.state == "pre" && it.start - wall in 0..SPORTS_BACKGROUND_SOON_MS }
        val starting = scores.events.any { it.state == "pre" && kotlin.math.abs(it.start - wall) <= SPORTS_BACKGROUND_STARTING_MS }
        val interval = when { starting -> SPORTS_BACKGROUND_STARTING_SCORES_MS; active || scores.events.isEmpty() -> SPORTS_BACKGROUND_SCORES_MS; else -> SPORTS_BACKGROUND_QUIET_MS }
        if (wall - scores.checked > interval) {
            checkLiveSports(); sportsBackgroundNotBefore = now + 5000; return
        }
        if (!active) { sportsBackgroundNotBefore = now + 60_000; return }
        refreshEventNames()
        val leagues = store.sportsLeagues; val followed = store.followedTeams; val favoriteSnapshot = favorites
        val profile = sportsStreamFilters(); val quality = videoInfo.toMap(); val hidden = unavailable.snapshot()
        val attempted = sportsWarmAttempted.toMap(); val ready = programmeIndex?.takeIf { it.isFor(snapshot) }
        val sourceEpoch = generation; val epoch = ++sportsBackgroundEpoch
        val namesPending = !eventNamesKnown && eventNamesTask?.isDone == false
        sportsBackgroundTask = sportsWarmWorker.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val at = System.currentTimeMillis()
            // Scores here are at most a few minutes old. Read as saved scores (over two minutes old), their games are held as
            // "checking live status" and none is live: the pass then saw no games and dropped every card's result.
            val games = SportsPanel.ordered(SportsSchedule.games(scores.copy(checked = at), snapshot, "live", favoriteSnapshot, at, matchChannels = false)
                .filter { it.leagueId in leagues && it.live(at) }, followed, at).take(SportsBrowseWork.MAX_GAMES)
            // Games starting within 15 minutes are looked up too: what they find carries into the live game, so a card plays the
            // moment its game starts. Their looks are kept apart, so a game that found nothing beforehand looks again at once.
            val soon = SportsSchedule.games(scores.copy(checked = at), snapshot, "today", favoriteSnapshot, at, matchChannels = false)
                .filter { it.leagueId in leagues && it.state == "pre" && it.start - at in 0..SportsStreamCache.KICKOFF_CARRY_MS }.sortedBy { it.start }.take(24)
            val token = sportsStreamCache.use(selected.id, sourceEpoch, snapshot, favoriteSnapshot)
            val labels = linkedMapOf<String, String>()
            games.forEach { game -> sportsStreamCache.get(token, game, at, forAuto = false, allowStale = true)?.let { labels[game.key] = sportsStreamSummary(it, snapshot, profile, quality, hidden, at, namesPending) } }
            fun lookKey(game: SportsGame) = if (game.state == "pre") "pre:${game.key}" else game.key
            fun cachedSoon(game: SportsGame) = sportsStreamCache.get(token, game, at, forAuto = false, allowStale = true) != null
            // Every game's first look, then a game still without a stream after five minutes. With the guide index a look is
            // cheap, so a few games share a step.
            val first = games.filter { it.key !in attempted && it.key !in labels } + soon.filter { lookKey(it) !in attempted && !cachedSoon(it) }
            val again = (games.filter { it.key !in labels && it.key in attempted } + soon.filter { lookKey(it) in attempted && !cachedSoon(it) })
                .filter { at - (attempted[lookKey(it)] ?: 0L) >= SPORTS_BACKGROUND_RETRY_MS }.sortedBy { attempted[lookKey(it)] ?: 0L }
            val todo = (first + again).take(if (ready != null) 3 else 1)
            val began = android.os.SystemClock.elapsedRealtime()
            for (game in todo) {
                if (Thread.currentThread().isInterrupted) break
                val result = runCatching { resolveSportsMatch(selected, game, snapshot, favoriteSnapshot, profile, quality, false, { _, _, _ -> }, preparedIndex = ready) }.getOrNull()
                val done = System.currentTimeMillis()
                val retained = result?.takeIf { sportsStreamCache.put(token, it, done) } ?: sportsStreamCache.get(token, game, done, forAuto = false, allowStale = true) ?: result
                // An upcoming game's card shows no stream yet; its result waits in the cache for kickoff.
                if (game.state != "pre") retained?.let { labels[game.key] = sportsStreamSummary(it, snapshot, profile, quality, hidden, done, namesPending) }
            }
            val searching = android.os.SystemClock.elapsedRealtime() - began
            val firstLeft = first.size - todo.count { it in first }
            if (Thread.currentThread().isInterrupted) return@submit
            handler.post {
                if (closed || epoch != sportsBackgroundEpoch || generation != sourceEpoch) return@post
                sportsBackgroundTask = null
                val keys = games.mapTo(hashSetOf()) { it.key }
                if (!sportsVisible) { if (keys.isNotEmpty()) sportsStreamSummaries.keys.retainAll(keys); sportsStreamSummaries.putAll(labels) }
                val finished = android.os.SystemClock.elapsedRealtime()
                // Ask for the guide index while more than a few first looks remain; let it go once the pass is done.
                sportsBackgroundIndexWanted = firstLeft > 3
                // Going full screen pauses an index build; ask again while it is still wanted and not built for this guide.
                if (sportsBackgroundIndexWanted && programmeIndex?.isFor(guide) != true && programmeIndexTask?.isDone != false) scheduleProgrammeIndex()
                if (todo.isNotEmpty()) {
                    todo.forEach { sportsWarmAttempted[lookKey(it)] = at }
                    if (sportsWarmAttempted.size > 2 * SportsBrowseWork.MAX_GAMES) sportsWarmAttempted.keys.retainAll(keys + soon.map(::lookKey))
                    val pass = sportsBackgroundPass ?: SportsBackgroundPass(finished)
                    pass.looks += todo.size; pass.searchMs += searching; if (ready != null) pass.indexed += todo.size
                    pass.soon += todo.count { it.state == "pre" }
                    sportsBackgroundPass = pass
                    sportsBackgroundNotBefore = finished + SPORTS_BACKGROUND_PAUSE_MS
                } else {
                    sportsBackgroundPass?.let { pass ->
                        // What the cards show: a result stays on its card after its cache entry lapses.
                        val found = games.count { game -> (labels[game.key] ?: sportsStreamSummaries[game.key])?.let { !unsearchedSummary(it) && !it.startsWith("No stream") && !it.startsWith("Select to") && it != SPORTS_CHECKING_NAMES } == true }
                        Diagnostics.sportsBackground("${games.size} live games · $found found a stream · ${pass.looks} looked up in ${(finished - pass.began + 500) / 1000} s" +
                            " · searching ${(pass.searchMs + 500) / 1000} s · ${pass.indexed} with the guide index" +
                            if (pass.soon > 0) " · ${pass.soon} about to start" else "")
                        Diagnostics.job("Sports cards", pass.began, finished)
                    }
                    sportsBackgroundPass = null
                    sportsBackgroundNotBefore = finished + SPORTS_BACKGROUND_IDLE_MS
                }
            }
        }
    }
    private fun prefetchSportsStream() {
        if (!started || closed || !sportsVisible || !guideVisible || sportsPanel.watching || multiview.active || sportsWarmActive.isNotEmpty()) return
        useSavedEventNames()
        // Searches wait for the scoreboard, a settled remote and the short guide scans, but not for the provider's event
        // channel names: those can take a minute, and cards look again when they arrive.
        val waits = listOfNotNull("scores".takeIf { liveSportsChecking && liveSports.leagues.isEmpty() }, "Sports to settle".takeIf { sportsExtrasDelay() > 0 },
            "the replay and RedZone scan".takeIf { sportsDestinationTask?.isDone == false }, "the guide read for other sports".takeIf { sportsCoverageTask?.isDone == false })
        if (waits.isNotEmpty()) {
            if (!sportsWarmStarted) sportsWarmWaits += waits
            handler.postDelayed(warmSportsStreams, 800)
            return
        }
        // Wait while the picture behind Sports starts or rebuffers. A channel that stopped, ended or failed has nothing to
        // protect, and waiting for it left every card on "Select to find stream".
        if (pictureNeedsRoom()) {
            if (!sportsWarmStarted) sportsWarmWaits += "the picture behind Sports"
            handler.postDelayed(warmSportsStreams, 1000); return
        }
        val selected = source ?: return
        val now = System.currentTimeMillis(); val snapshot = guide; val sourceEpoch = generation
        // Read the cards on screen now. The list taken as the games arrived could describe the cards they replaced, and then
        // only the top row was searched until the cursor moved.
        sportsUpgradeKeys = sportsPanel.visibleGameKeys() + listOfNotNull(sportsWarmPriority?.key)
        val plan = SportsBrowseWork.plan(sportsWarmGames.filter { it.live(now) }, sportsUpgradeKeys, sportsWarmPriority, store.followedTeams)
        val games = plan.all
        if (games.isEmpty()) { sportsWarmPending = false; return }
        val ready = programmeIndex?.takeIf { it.isFor(snapshot) }
        // Without the guide index each card reads the whole lineup. One index makes the rest of the slate cheap.
        if (ready == null && games.size > 1) wantSportsIndex()
        val epoch = ++sportsWarmEpoch; val favoriteSnapshot = favorites; val profile = sportsStreamFilters()
        val quality = videoInfo.toMap(); val hidden = unavailable.snapshot(); val attempted = sportsWarmAttempted.toMap(); val upgrades = sportsUpgradeKeys
        val shown = sportsStreamSummaries.toMap()
        // Until the first event names arrive, a game nothing names yet may still be on an event channel.
        val namesPending = !eventNamesKnown && eventNamesTask?.isDone == false
        val firstRound = !sportsWarmStarted
        if (!sportsWarmStarted) {
            sportsWarmStarted = true
            Diagnostics.sports("Cards started looking for streams${if (sportsWarmWaits.isEmpty()) "" else " · waited for ${sportsWarmWaits.joinToString(", ")}"}", keep = true)
        }
        var look = SportsBrowseWork.Look.FIRST_NEAR
        // Behind a picture that still struggles only the saved guide is searched; the provider is not asked as well.
        val pictureClear = pictureRoomSince == 0L
        sportsWarmPending = false; sportsWarmActive = setOf(games.first().key)
        sportsWarmTask = sportsWarmWorker.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try {
                val token = sportsStreamCache.use(selected.id, sourceEpoch, snapshot, favoriteSnapshot)
                if (Thread.currentThread().isInterrupted) return@submit
                val summaries = linkedMapOf<String, String>()
                if (firstRound) {
                    val known = games.count { sportsStreamCache.get(token, it, now, forAuto = false, allowStale = true) != null }
                    if (known > 0) Diagnostics.sports("$known of ${games.size} live cards were ready from the background", keep = true)
                }
                // Labels are refreshed for the cards on screen, and for a card further down that has none yet: its game may
                // have been looked up in the background before Sports opened.
                (plan.near + plan.later.filter { shown[it.key] == SPORTS_CHECKING_NAMES || unsearchedSummary(shown[it.key]) }).forEach { game ->
                    val cached = sportsStreamCache.get(token, game, now, forAuto = false, allowStale = true)
                    // A card keeps what it last found while it is checked again (fresh event names empty the cache).
                    summaries[game.key] = cached?.let { sportsStreamSummary(it, snapshot, profile, quality, hidden, now, namesPending) }
                        ?: shown[game.key]?.takeUnless(::unsearchedSummary) ?: "Select to find stream"
                }
                // Every live game gets its first look (the cards on screen first) before any card is looked at again.
                val steps = SportsBrowseWork.queue(plan,
                    looked = { it.key in attempted || sportsStreamCache.get(token, it, now, forAuto = false, allowStale = true) != null },
                    upgrade = { it.key in upgrades && sportsStreamCache.get(token, it, now, forAuto = false)?.needsUpgrade(profile, quality, now) == true },
                    due = { target, close -> sportsStreamCache.get(token, target, now, forAuto = false) == null &&
                        now - (attempted[target.key] ?: 0L) >= (if (close) SPORTS_WARM_RETRY_MS else SPORTS_WARM_LATER_RETRY_MS) },
                    lastLook = { attempted[it.key] ?: 0L })
                val step = steps.firstOrNull(); val game = step?.game
                val finished = mutableSetOf<String>()
                if (step != null && game != null) {
                    look = step.look
                    // With the guide index a look is cheap, so two more games share the round. Only the first asks a provider.
                    val batch = listOf(game) + if (ready == null) emptyList() else steps.asSequence().drop(1)
                        .filter { it.look != SportsBrowseWork.Look.UPGRADE }.map { it.game }.take(2).toList()
                    // Only a card that has never shown a result says "Finding stream"; one being checked again keeps its result.
                    val pending = batch.filter { sportsStreamCache.get(token, it, now, forAuto = false, allowStale = true) == null && unsearchedSummary(shown[it.key]) }.mapTo(hashSetOf()) { it.key }
                    handler.post {
                        if (!closed && epoch == sportsWarmEpoch) {
                            sportsWarmActive = batch.mapTo(hashSetOf()) { it.key }
                            sportsWarmActive.forEach { sportsWarmAttempted[it] = now }
                            pending.forEach { sportsStreamSummaries[it] = "Finding stream…" }
                            if (pending.isNotEmpty()) sportsPanel.updateStreamSummaries(sportsStreamSummaries)
                        }
                    }
                    // Other visible games share the read-only index. Only the priority game can confirm with a provider.
                    val tasks = batch.map { target -> java.util.concurrent.Callable {
                        val cachedMatch = sportsStreamCache.get(token, target, now, forAuto = false, allowStale = true)
                        val confirm = pictureClear && target == game && cachedMatch?.needsUpgrade(profile, quality, now) == true
                        // The card shows a loading bar while it looks, so per-step counts are not sent to the screen.
                        val result = runCatching { resolveSportsMatch(selected, target, snapshot, favoriteSnapshot, profile, quality, confirm, { _, _, _ -> },
                            cached = cachedMatch, preparedIndex = ready) }.getOrNull()
                        val at = System.currentTimeMillis()
                        val retained = result?.takeIf { sportsStreamCache.put(token, it, at) }
                            ?: sportsStreamCache.get(token, target, at, forAuto = false, allowStale = true)
                        val summary = retained?.let { sportsStreamSummary(it, snapshot, profile, quality, hidden, at, namesPending) }
                            ?: shown[target.key]?.takeUnless(::unsearchedSummary)?.takeUnless { it == "Select to finish stream search" } ?: "Select to finish stream search"
                        Triple(target.key, summary, result?.game?.coverageComplete == true)
                    } }
                    sportsLocalWarmWorkers.invokeAll(tasks).forEach { task ->
                        val (key, summary, complete) = task.get()
                        summaries[key] = summary
                        if (complete && summary == "Select to finish stream search") finished.add(key)
                    }
                }
                if (Thread.currentThread().isInterrupted) return@submit
                handler.post {
                    if (closed || epoch != sportsWarmEpoch || generation != sourceEpoch) return@post
                    sportsWarmTask = null; sportsWarmActive = emptySet()
                    val visible = (sportsWarmGames + listOfNotNull(sportsWarmPriority)).map { it.key }.toSet()
                    sportsStreamSummaries.putAll(summaries.filterKeys { it in visible })
                    if (sportsWarmAttempted.size > 64) sportsWarmAttempted.keys.retainAll(visible)
                    finished.forEach(sportsWarmAttempted::remove)
                    sportsPanel.updateStreamSummaries(sportsStreamSummaries)
                    noteSportsWarmDone()
                    // Games off screen are looked up more slowly, so a large slate never competes with the remote or the picture.
                    val pause = when (look) { SportsBrowseWork.Look.FIRST_NEAR -> 250L; SportsBrowseWork.Look.FIRST -> 400L; else -> SPORTS_WARM_LATER_PAUSE_MS }
                    if (started && sportsVisible && guideVisible && !sportsPanel.watching && (sportsWarmPending || game != null)) handler.postDelayed(warmSportsStreams, pause)
                }
            } catch (_: Exception) {
                if (!Thread.currentThread().isInterrupted) handler.post {
                    if (!closed && epoch == sportsWarmEpoch) {
                        sportsWarmTask = null; sportsWarmActive = emptySet(); sportsWarmPending = false
                        sportsStreamSummaries.replaceAll { _, value -> if (value.startsWith("Finding stream")) "Select to find stream" else value }
                        sportsPanel.updateStreamSummaries(sportsStreamSummaries)
                    }
                }
            }

        }
    }
    private fun clearSportsPlayback() { sportsPlaybackPlan = null; pendingSportsTune = null }
    private fun playNextSportsCandidate(reason: String): Boolean {
        val plan = sportsPlaybackPlan ?: return false
        val selected = source ?: return false
        val next = plan.next { channel -> !unavailable.contains(channel.id, System.currentTimeMillis()) && allowed(channel) && (SportsStreams.datedTitle(plan.game, channel) || !SportsStreams.conflictingCoverage(plan.game, channel, guide, System.currentTimeMillis())) &&
            guide.channels.any { it.id == channel.id && it.url == channel.url } } ?: return false
        tune(next, plan.trace); sportsPlaybackPlan = plan; pendingSportsTune = next.id
        watchingSports = sportsResults?.takeIf { it.game.key == plan.game.key } ?: GameStreams(plan.game, plan.candidates)
        val exact = plan.game.broadcasts.any { it.channel.id == next.id && System.currentTimeMillis() in it.programme.start until it.programme.end } || plan.game.titleMatches.any { it.id == next.id }
        if (!exact) sportsPanel.showMatchNotice("Trying broadcaster match · game coverage unconfirmed")
        sportsPanel.matchingProgress(plan.game, "$reason · ${next.name}")
        // The banner already names the channel. A system toast would cover the games bar.
        if (nowPlaying.isShown) nowPlaying.message(reason)
        return true
    }
    private fun recoverBufferedSports(now: Long, buffering: Boolean): Boolean {
        val context = watchingSports?.takeIf { it.game.live(System.currentTimeMillis()) && System.currentTimeMillis() < it.game.end && it.channels.any { candidate -> candidate.id == current?.id } }
        val active = store.sportsAutoFailover && !failedBehindPage && started && onDemand == null && !multiview.active && hasPlayedChannel && player.playerError == null && !retryPanel.isVisible && player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        if (!sportsRecovery.due(context?.game?.key, current?.id, now, buffering, active, store.sportsFailoverSeconds * 1000L)) return false
        val game = context?.game ?: return false; val failed = current ?: return false
        sportsPlaybackPlan?.takeIf { it.game.key == game.key }?.attemptedIds?.let(sportsRecovery::remember)
        val choices = streamHealth.order(SportsStreams.automaticChoices(game, sportsStreamFilters(), videoInfo, guide, System.currentTimeMillis()) { channel ->
            channel.id != failed.id && sportsRecovery.allows(channel.id) && allowed(channel) && !unavailable.contains(channel.id, System.currentTimeMillis())
        }, videoInfo, now)
        val next = choices.firstOrNull() ?: return false
        streamHealth.problem(failed.id, now, true)
        val plan = SportsPlaybackPlan(game, choices, backgroundRecovery = true)
        sportsPlaybackPlan = plan
        journal(PlaybackJournal.Event.FAILOVER)
        if (!playNextSportsCandidate("Buffering · switching game stream")) return false
        sportsRecovery.switched(failed.id, next.id, now)
        watchingSports = context
        return true
    }
    /**
     * The game on the playing channel. Reading team names took half a second on an onn 4K Pro, so the screen thread
     * only reads a remembered answer; a new channel or listing is worked out in the background, then the views that
     * show it refresh. [immediate] = true (an explicit remote action) works it out immediately instead.
     */
    private fun playbackGame(immediate: Boolean = false): GameStreams? {
        if (onDemand != null) return null
        val channel = current ?: return null
        val now = System.currentTimeMillis()
        watchingSports?.takeIf { now in it.game.start until maxOf(it.game.end, it.game.start + 6 * 3600000L) && it.channels.any { stream -> stream.id == channel.id && stream.url == channel.url } }?.let { return it }
        // Channels opened from the guide can identify a matchup from their current EPG or title.
        val programme = guide.at(channel, now)
        // Reading team names costs real time on a TV and this runs on the screen thread several times a minute:
        // remember the answer for this channel and listing.
        playbackGameMemo?.takeIf { it.channel === channel && it.programme === programme }?.let { return it.result }
        val key = guide.key(channel)
        if (immediate) return findPlaybackGame(channel, programme, key, System.currentTimeMillis()).also { playbackGameMemo = PlaybackGameMemo(channel, programme, it) }
        if (playbackGamePending?.let { it.channel === channel && it.programme === programme } != true) {
            val pending = PlaybackGameMemo(channel, programme, null); playbackGamePending = pending
            val at = System.currentTimeMillis()
            imports.execute {
                val result = runCatching { findPlaybackGame(channel, programme, key, at) }.getOrNull()
                handler.post {
                    if (closed || playbackGamePending !== pending) return@post
                    playbackGamePending = null; playbackGameMemo = PlaybackGameMemo(channel, programme, result)
                    if (result != null) playbackGameKnown()
                }
            }
        }
        return null
    }
    private fun findPlaybackGame(channel: Channel, programme: Programme?, key: String, now: Long): GameStreams? {
        val title = Programme(key, channel.name, now, now + 3 * 3600000L)
        val listing = programme?.takeIf { SportsGuide.teams(it, channel.group) != null } ?: title
        val teams = SportsGuide.teams(listing, channel.group) ?: return null
        return GameStreams(SportsGame(teams, listing.start, listing.end, listOf(SportsBroadcast(channel, listing))), listOf(channel))
    }
    /** Views that name the playing game catch up once it is known. */
    private fun playbackGameKnown() {
        scoreDelayPlayingKey = if (onDemand == null) playbackGame()?.game?.key else null
        if (::sportsPanel.isInitialized && sportsVisible) sportsPanel.refreshStreams()
        if (::details.isInitialized && details.isVisible) refreshDetails()
        retryPanel.findViewWithTag<View>("sports-other-streams")?.let { if (retryPanel.isVisible) it.isVisible = true }
    }
    private var playbackGamePending: PlaybackGameMemo? = null
    private class PlaybackGameMemo(val channel: Channel, val programme: Programme?, val result: GameStreams?)
    private var playbackGameMemo: PlaybackGameMemo? = null
    private fun showOtherGameStreams() {
        if (watchingRedZone) { sportsVisible = true; applyFilter(); showGuide(true); findRedZone(false); return }
        val context = playbackGame(immediate = true) ?: return
        showGameStreamChoices(context, "Choose another stream for ${context.game.title}")
    }
    private fun showSportsAlternatives(message: String) {
        val context = playbackGame(immediate = true) ?: sportsPlaybackPlan?.let { GameStreams(it.game, it.candidates) } ?: return
        showGameStreamChoices(context, message)
    }
    private fun showGameStreamChoices(context: GameStreams, message: String) {
        if (source == null) return
        val now = System.currentTimeMillis(); val lineup = guide.channels.associateBy { it.id }
        val known = SportsStreams.results(context.game, sportsStreamFilters().copy(minHeight = 0, excludedFps = emptySet()), videoInfo, guide, now) {
            !unavailable.contains(it.id, now) && allowed(it)
        }.mapNotNull { lineup[it.id] }
        val choices = streamHealth.order(known.distinctBy { it.id }, videoInfo, android.os.SystemClock.elapsedRealtime())
        stopSportsPrefetch(); clearSportsPlayback(); closeDetails()
        ++sportsMatchEpoch; sportsMatchTask?.cancel(true); retryPanel.visibility = View.GONE; playbackLoading.visibility = View.GONE
        sportsVisible = true; showGameInfo(context.game); applyFilter()
        sportsPanel.matching(context.game); showGuide(true)
        if (choices.none { it.id != current?.id }) { selectGame(context.game); return }
        sportsResults = GameStreams(context.game, choices); sportsChannels = choices.take(4)
        val note = if (choices.size == 1 && choices[0].id == current?.id && SportsStreams.coverage(context.game, choices[0], guide, now) != SportsStreams.Coverage.UNCONFIRMED) "This is the only confirmed game feed right now. Resolution labels alone do not confirm coverage or availability." else message
        sportsPanel.showStreams(context.game, choices, note) { channel -> (if (channel.id == current?.id) "Current · " else "") + gameStreamLabel(context.game, channel) }
    }
    private fun gameStreamLabel(game: SportsGame, channel: Channel): String {
        val now = System.currentTimeMillis()
        val coverage = when (SportsStreams.coverage(game, channel, guide, now)) {
            SportsStreams.Coverage.EPG -> if (game.state == "pre") "Scheduled EPG match" else "EPG matched"
            SportsStreams.Coverage.CHANNEL_TITLE -> "Channel title matched"
            SportsStreams.Coverage.UNCONFIRMED -> "Possible coverage · not confirmed"
        }
        val health = if (streamHealth.status(channel.id, android.os.SystemClock.elapsedRealtime()) > 0) " · Recent playback failure" else ""
        return (if (channel.id in favorites) "★ " else "") + channelLabel(channel) + " · " + channel.qualityLabel(videoInfo[channel.id]) + " · " + coverage + health
    }
    private fun resolveSportsMatch(selected: Source, game: SportsGame, snapshot: Guide, favoritesSnapshot: Set<String>,
        profile: GuideFilters, quality: Map<String, VideoInfo>, confirm: Boolean, progress: (String, Int, Int) -> Unit, cached: SportsStreamCache.Match? = null,
        trace: SportsClickTrace? = null, preparedIndex: GuideProgrammeIndex? = programmeIndex, playNow: Boolean = false): SportsStreamCache.Match {
        var lastProgress = 0L
        // Finish the finite, cancellable local pass across every enabled provider. A timeout
        // here previously turned an incomplete scan into a false "no matches" result.
        var result = cached?.game ?: SportsSchedule.match(game, snapshot, favoritesSnapshot, System.currentTimeMillis(), quality = quality, trace = trace, index = preparedIndex) { checked, total ->
            val now = System.nanoTime()
            if (now - lastProgress > 100_000_000L || checked == total) { lastProgress = now; progress(SportsPanel.SEARCHING, checked, total) }
        }
        val warmed = cached?.warmed.orEmpty().toMutableMap()
        // With a guide link, Sports asks the provider about the channels the link has no listings for, as the guide does.
        val needsProvider = enabledSources().any { it.kind == "xtream" }
        val coverageNow = System.currentTimeMillis()
        val locallyConfirmed = result.broadcasts.any { game.state == "pre" || coverageNow in it.programme.start until it.programme.end } || result.titleMatches.isNotEmpty()
        val confirmationFloor = SportsStreams.confirmationFloor(result, profile, quality, coverageNow)
        // OK on a live game plays a channel the guide or its name already confirms. Asking providers about sharper feeds
        // first took about six seconds on an onn 4K Pro with the picture stopped; that search still runs when nothing
        // local confirms the game, and the card's background warm-up keeps looking for sharper feeds.
        val playable = playNow && game.live(coverageNow) && locallyConfirmed &&
            SportsStreams.automaticChoices(result, profile, quality, snapshot, coverageNow).isNotEmpty()
        if (confirm && !playable && needsProvider && confirmationFloor != null && (game.state != "pre" || game.start < coverageNow + 3 * 86400000L) && !Thread.currentThread().isInterrupted) {
            val choices = SportsStreams.rank(result, profile.copy(excludedFps = emptySet()), quality)
            val targets = SportsStreams.confirmationTargets(game, snapshot, choices, favoritesSnapshot, quality, System.currentTimeMillis(), betterThanHeight = confirmationFloor)
                .filter { channel -> owner(channel)?.let { source -> providerEpgFor(source, channel, coverageNow, snapshot) } == true }
            if (targets.isNotEmpty()) {
                val targetOrder = SportsStreams.preferenceComparator(profile, quality); val bestTarget = targets.minWith(targetOrder)
                val label = if (game.state == "pre") SportsPanel.CHECKING_SCHEDULES else SportsPanel.CONFIRMING
                progress(label, 0, targets.size)
                val replies = SportsCoverageLookup.load(targets, sportsLookupWorkers,
                    get = { channel, timeout -> XtreamEpg.load(owner(channel) ?: selected, channel, if (game.state == "pre") 72 else 6, timeout) },
                    confirmed = { channel, entries ->
                        targetOrder.compare(channel, bestTarget) <= 0 &&
                            SportsSchedule.match(game, Guide(listOf(channel), mapOf(snapshot.key(channel) to entries)), favoritesSnapshot, System.currentTimeMillis()).broadcasts.isNotEmpty()
                    }, trace = trace, progress = { checked, total -> progress(label, checked, total) })
                replies.forEach { (channel, entries) -> warmed[snapshot.key(channel)] = entries }
                if (warmed.isNotEmpty()) {
                    val fresh = SportsSchedule.match(game, Guide(targets, warmed), favoritesSnapshot, System.currentTimeMillis())
                    val broadcasts = (result.broadcasts + fresh.broadcasts).distinctBy { it.channel.id }; val ids = broadcasts.map { it.channel.id }.toSet()
                    result = result.copy(broadcasts = broadcasts, candidates = result.candidates.filter { it.id !in ids }, titleMatches = result.titleMatches.filter { it.id !in ids })
                }
            }
        }
        return SportsStreamCache.Match(result, warmed, confirm || !needsProvider || locallyConfirmed, upgradeChecked = (confirm && !playable) || !needsProvider || cached?.upgradeChecked == true)
    }
    private fun selectGame(game: SportsGame, autoWatch: Boolean = false) = selectSportsGame(game, autoWatch, false)
    private fun selectSportsGame(game: SportsGame, autoWatch: Boolean, fromScores: Boolean, trace: SportsClickTrace? = performanceOverlay?.sports?.begin(game.key, autoWatch)) {
        redZoneAutoPending = false
        if (game.state == "post") { trace?.finish("replay path"); findSportsReplay(game); return }
        stopSportsPrefetch(); clearSportsPlayback()
        pendingSportsTune = null; sportsMatchTask?.cancel(true)
        val selected = source ?: run { trace?.finish("no playlist"); toast("Add a playlist in Settings to find streams"); return }; val snapshot = guide; val favoritesSnapshot = favorites
        val profile = sportsStreamFilters(); val quality = videoInfo.toMap(); val sourceEpoch = generation
        val reminderWatch = gameWatchPanel.isVisible
        val fastCached = sportsStreamCache.peek(selected.id, sourceEpoch, snapshot, favoritesSnapshot, game, System.currentTimeMillis(), forAuto = autoWatch, trace = trace)
        if (fromScores) selectedGame = game else showGameInfo(game)
        val matchEpoch = ++sportsMatchEpoch
        if (!fromScores) sportsPanel.matching(game)
        fun targetActive() = if (fromScores) (scoreStrip.isVisible || quickGameStep == game.key) && scoreStripLoading == game.key else sportsVisible && sportsPanel.showingStreams(game)
        // Without the games bar on screen (Up/Down changing game), a failure shows as a notice instead.
        fun stripTuning(message: String?) { if (message == null) scoreStrip.tuning(null) else scoreStrip.tuning(game.key, message); if (message != null && !scoreStrip.isVisible) briefNotice(message) }
        fun present(prepared: SportsStreamCache.Match) {
            val warmed = prepared.warmed; val matched = prepared.game
            if (closed || !started || generation != sourceEpoch || source?.id != selected.id || !targetActive() || matchEpoch != sportsMatchEpoch) {
                trace?.finish("selection left"); return
            }
            val now = System.currentTimeMillis()
            if (prepared.needsRefresh(snapshot, guide, now, trace)) { selectSportsGame(game, autoWatch, fromScores, trace); return }
            val (mergedGuide, _) = prepared.mergeGuide(guide, now)
            guide = mergedGuide
            if (warmed.isNotEmpty()) {
                cancelEpgSave(); handler.postDelayed(cacheEpg, 30000)
            }
            val latestQuality = videoInfo.toMap()
            val alternatives = streamHealth.order(SportsStreams.automaticChoices(matched, profile, latestQuality, guide, now) { !unavailable.contains(it.id, now) && allowed(it) }, latestQuality, android.os.SystemClock.elapsedRealtime())
            val choices = SportsStreams.results(matched, profile.copy(minHeight = 0, excludedFps = emptySet()), latestQuality, guide, now) {
                (game.state == "pre" || !unavailable.contains(it.id, now)) && allowed(it)
            }
            val channels = streamHealth.order((alternatives + choices).distinctBy { it.id }
                .filter { game.state != "pre" || matched.broadcasts.any { broadcast -> broadcast.channel.id == it.id } }, latestQuality, android.os.SystemClock.elapsedRealtime())
            sportsResults = GameStreams(matched, channels)
            val streamLabel: (Channel) -> String = { (if (it.id == current?.id) "Current · " else "") + gameStreamLabel(matched, it) }
            if (fromScores) {
                scoreStripLoading = null
                quickGameStep = null
                if (alternatives.isEmpty()) { trace?.finish("no confirmed feed"); stripTuning("No confirmed feed · Try Sports"); return }
                scoreStrip.tuning(null)
                sportsPlaybackPlan = SportsPlaybackPlan(matched, alternatives, backgroundRecovery = true).also { it.trace = trace }
                if (playNextSportsCandidate("Opening game stream")) { scoreStrip.releaseFocus(); syncScoreStrip() }
                else { trace?.finish("no available feed"); stripTuning("No available feed · Try Sports") }
                return
            }
            if (autoWatch) {
                if (alternatives.isNotEmpty()) {
                    showGameInfo(matched); sportsChannels = channels.take(4)
                    sportsPanel.showStreams(matched, channels, null, streamLabel)
                    multiview.close(); sportsPlaybackPlan = SportsPlaybackPlan(matched, alternatives).also { it.trace = trace }
                    if (reminderWatch) gameWatchPanel.dismiss()
                    showGuide(false)
                    if (!playNextSportsCandidate("Opening best game stream")) {
                        trace?.choices(channels.size); showSportsAlternatives("The available streams changed. Choose another result.")
                    }
                    return
                }
            }
            showGameInfo(matched); sportsChannels = channels.take(4); scheduleEpg()
            if (channels.isEmpty()) trace?.finish("no results") else trace?.choices(channels.size)
            sportsPanel.showStreams(matched, channels, if (autoWatch) SportsStreams.unavailableReason(matched, channels, latestQuality, now) else null, streamLabel)
            if (reminderWatch) { gameWatchPanel.dismiss(); applyFilter(); showGuide(true) }
        }
        if (fastCached != null && fastCached.autoReady) { present(fastCached); return }
        sportsMatchTask = sportsMatchWorker.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val cacheContext = sportsStreamCache.use(selected.id, sourceEpoch, snapshot, favoritesSnapshot)
            val cached = sportsStreamCache.get(cacheContext, game, System.currentTimeMillis(), forAuto = autoWatch)
            trace?.workerCache(cached?.autoReady == true)
            if (cached != null && cached.autoReady) { handler.post { present(cached) }; return@submit }
            fun progress(message: String, checked: Int, total: Int) { handler.post { if (!closed && started && matchEpoch == sportsMatchEpoch && targetActive()) {
                // Progress stays in the games bar; with the bar closed the "Next game" notice stays put.
                if (fromScores) scoreStrip.tuning(game.key, message) else sportsPanel.matchingProgress(game, message, checked, total)
                if (reminderWatch && gameWatchPanel.isVisible) gameWatchPanel.update(message, checked, total)
            } } }
            val prepared = runCatching { resolveSportsMatch(selected, game, snapshot, favoritesSnapshot, profile, quality, true, ::progress, cached, trace, playNow = autoWatch) }.getOrElse {
                trace?.finish(if (Thread.currentThread().isInterrupted) "cancelled" else "matching failed")
                if (!Thread.currentThread().isInterrupted) handler.post {
                    if (!closed && started && sourceEpoch == generation && matchEpoch == sportsMatchEpoch && targetActive()) {
                        if (fromScores) { scoreStripLoading = null; quickGameStep = null; stripTuning("Could not find stream · Retry"); return@post }
                        sportsPanel.showMatchNotice("Could not finish finding this game. Go back and try again.")
                        if (reminderWatch) { gameWatchPanel.dismiss(); applyFilter(); showGuide(true) }
                    }
                }
                return@submit
            }
            sportsStreamCache.put(cacheContext, prepared, System.currentTimeMillis())
            handler.post { present(prepared) }
        }
    }

    private fun startMultiview(channel: Channel) {
        clearSportsPlayback(); stopSportsPrefetch()
        val selected = owner(channel) ?: return
        if (current == null || !hasPlayedChannel) { tune(channel); toast("Start a live channel, then open Multiview"); return }
        if (channel.id == current?.id) {
            showGuide(false); closeDetails(); nowPlaying.hide(immediate = true); frameRates.clear()
            multiview.open(current!!.name, current!!.id); return
        }
        if (!Network.allowed(channel.url, selected.allowHttp)) { toast("This stream needs HTTP permission in playlist settings"); return }
        showGuide(false); nowPlaying.hide(immediate = true); frameRates.clear()
        val url = when (store.streamFormat(selected)) { "ts" -> StreamUrls.format(channel.url, "ts"); "hls" -> StreamUrls.format(channel.url, "m3u8"); else -> workingUrls[channel.id] } ?: channel.url
        multiview.start(channel, url, current?.name.orEmpty(), current?.id.orEmpty())
    }
    private fun previousChannel(): Channel? {
        val selected = source ?: return null
        val last = store.last(selected)
        val prior = store.recentFeeds.firstNotNullOfOrNull { id ->
            if (id == current?.id) null else channelIndex.find(guide.channels, id)
        } ?: channelIndex.find(guide.channels, if (current?.id != last) last else store.previous(selected))
        return prior?.takeUnless { it.id == current?.id || unavailable.contains(it.id, System.currentTimeMillis()) }
    }
    private fun recallPrevious() {
        val prior = previousChannel()
        if (prior == null) { toast("No previous available channel yet"); return }
        tune(prior)
        showGuide(false)
    }
    private fun refreshDetails() {
        val channel = current ?: return
        val now = System.currentTimeMillis(); val programme = guide.at(channel, now)
        val next = guide.programmes[guide.key(channel)]?.firstOrNull { it.start >= (programme?.end ?: now) }
        val recentIds = (store.recentFeeds.ifEmpty { source?.let(store::recent).orEmpty() }).filter { it != channel.id }
        val recent = channelIndex.recent(guide.channels, recentIds)
        val target = programme?.let(VodStart::request)
        val selected = owner(channel)
        val canVod = target != null && enabledSources().any { library.repository.matches(it, target).isNotEmpty() }
        val status = if (selected?.kind == "xtream" && target != null) playlistSearch.catalogStatus(selected, if (target.episode == null) setOf("movie", "series") else setOf("series")) else null
        val availability = if (status == null) VodAvailability.Status(false, "") else vodAvailability.update(
            listOf(channel.id, programme?.start, programme?.end, target, sources), android.os.SystemClock.elapsedRealtime(),
            canVod, status.complete, status.checking, status.failed)
        details.update(channel, programme, next, (videoInfo[channel.id]?.label() ?: "Quality unverified") + (if (enabledSources().size > 1) " · ${selected?.name.orEmpty()}" else ""), channel.id in favorites, previousChannel() != null, Catchup.supported(channel), recent, selected?.allowHttp == true, (if (watchingRedZone) "NFL RedZone" else playbackGame()?.game?.title), canVod, target?.let(VodStart::targetLabel).orEmpty(), availability.checking, availability.message,
            !watchingRedZone && startOverOffered(channel, programme, now))
        details.message(audioWarning())
        handler.removeCallbacks(updateVodDetails)
        if (details.isVisible && availability.checking) handler.postDelayed(updateVodDetails, 1000)
    }
    private var catchupChannelsSeen: List<Channel>? = null
    private var catchupInPlaylist = false
    /** Whether something on air can be watched from its start on [channel], or on a channel that shows the same thing. */
    private class StartOverOffer(val channels: List<Channel>, val channel: String, val start: Long, val game: String?, val at: Long, val found: StartOver? = null) {
        fun same(other: StartOverOffer) = channels === other.channels && channel == other.channel && start == other.start && game == other.game
    }
    private var startOverOffer: StartOverOffer? = null
    private var startOverPending: StartOverOffer? = null
    private var startOverOfferTask: java.util.concurrent.Future<*>? = null
    internal var siblingSearch: (Channel, List<Channel>) -> List<Channel> = StartOvers::siblings
    /**
     * Shows From start when something on air began a few minutes ago and there is catch-up to play it from: the playing
     * channel's own, or an archive found for the same game or programme. Finding one reads names and listings across the
     * whole lineup, so it runs in the background, and the button appears only once one is found.
     */
    private fun startOverOffered(channel: Channel, programme: Programme?, now: Long): Boolean {
        val streams = playbackGame()
        val start = StartOvers.start(programme, streams?.game, now) ?: return false
        if (Catchup.supported(channel) && start >= now - channel.catchupDays * 86400000L) return true
        if (catchupChannelsSeen !== guide.channels) { catchupChannelsSeen = guide.channels; catchupInPlaylist = guide.channels.any { !it.media && Catchup.supported(it) } }
        if (!catchupInPlaylist) return false
        val asked = StartOverOffer(guide.channels, channel.id, start, streams?.game?.key, now)
        val known = startOverOffer?.takeIf { it.same(asked) }
        // None found: listings still load, so it is looked for again later.
        if (known != null && (known.found != null || now - known.at < 5 * 60000L)) return known.found != null
        if (startOverPending?.same(asked) == true) return false
        startOverPending = asked; startOverOfferTask?.cancel(true)
        val search = startOverSearch(channel, programme, streams, now)
        startOverOfferTask = siblingWorker.submit {
            val found = runCatching(search).getOrNull()
            handler.post {
                if (closed || startOverPending !== asked) return@post
                startOverPending = null; startOverOffer = StartOverOffer(asked.channels, asked.channel, asked.start, asked.game, asked.at, found)
                if (found != null && current?.id == channel.id && details.isVisible) refreshDetails()
            }
        }
        return false
    }
    /** What plays [live]'s game or programme from its start. Built on the screen thread; the search it returns runs on a worker. */
    private fun startOverSearch(live: Channel, programme: Programme?, streams: GameStreams?, now: Long): () -> StartOver? {
        val snapshot = guide; val quality = HashMap(videoInfo); val profile = sportsStreamFilters().copy(minHeight = 0, excludedFps = emptySet())
        val ended = unavailable.snapshot(); val find = siblingSearch
        val owners = sources
        val programmeTitle = programme?.title.orEmpty()
        var evidencedIds = emptySet<String>()
        // A sibling plays only if its own listing, or the provider's archive listing, shows the same programme at the start;
        // with no listing anywhere, the same channel name stands.
        val confirm = { channel: Channel, start: Long ->
            if (channel.id in evidencedIds) true else {
                val listing = snapshot.at(channel, start + 60000) ?: owners.firstOrNull { it.id == playlistId(channel) }?.takeIf { it.kind == "xtream" }?.let { selected ->
                    runCatching { Catchup.load(selected, channel, 8000) }.getOrNull()?.firstOrNull { start + 60000 >= it.start && start + 60000 < it.end }
                }
                listing == null || StartOvers.sameProgramme(listing, programmeTitle, streams?.game)
            }
        }
        return search@{
            // Every stream Other streams would offer for this game, confirmed by its listing or channel name (never a guess):
            // a game opened from the guide otherwise knows only the channel playing, and listings alone missed event channels.
            val confirmed = streams?.game?.let { game ->
                val lineup = snapshot.channels.associateBy { it.id }
                SportsStreams.results(game, profile, quality, snapshot, now) { (ended[it.id] ?: 0) <= now && allowed(it) }
                    .filter { SportsStreams.coverage(game, it, snapshot, now) != SportsStreams.Coverage.UNCONFIRMED }.mapNotNull { lineup[it.id] }
            }.orEmpty()
            val evidenced = (streams?.channels.orEmpty() + confirmed).distinctBy { it.id }
            evidencedIds = evidenced.mapTo(hashSetOf()) { it.id }
            // Quality versions of the playing channel: a provider often archives only the HD copy, which may have no listing.
            val siblings = runCatching { find(live, snapshot.channels) }.getOrDefault(emptyList())
            Diagnostics.action("From start: ${streams?.game?.title ?: programme?.title ?: live.name} · ${evidenced.size} streams, ${evidenced.count(Catchup::supported)} with catch-up, ${siblings.size} other versions with catch-up")
            StartOvers.choose(live, programme, streams?.game, (evidenced + siblings).distinctBy { it.id }, snapshot, quality, now, confirm)
        }
    }
    private fun watchFromStart() {
        val live = current ?: return; val now = System.currentTimeMillis()
        val streams = playbackGame(immediate = true); val programme = guide.at(live, now)
        // The archive found when the button was shown, up to now.
        val known = startOverOffer?.takeIf { it.channels === guide.channels && it.channel == live.id && it.game == streams?.game?.key && it.start == StartOvers.start(programme, streams?.game, now) }?.found
        val search = known?.let { { it.extended(now) } } ?: startOverSearch(live, programme, streams, now)
        startOverTask?.cancel(true)
        if (known == null && !Catchup.supported(live)) briefNotice("Finding catch-up for this ${if (streams != null) "game" else "programme"}…")
        startOverTask = startOverWorker.submit {
            val choice = runCatching(search)
            choice.exceptionOrNull()?.let { Diagnostics.action("From start failed: ${it.javaClass.simpleName}") }
            handler.post {
                if (closed || current?.id != live.id || onDemand != null) return@post
                startOverTask = null
                val found = choice.getOrNull()
                Diagnostics.action(found?.let { "From start: archive on ${it.archive.name}" } ?: "From start: no archive found")
                if (found == null) { briefNotice("No catch-up found for this ${if (streams != null) "game" else "programme"}"); return@post }
                playStartOver(found, streams, 0)
                if (startOver != null && found.archive.id != found.live.id) briefNotice("From start on ${found.archive.name} · Go live returns to ${found.live.name}")
            }
        }
    }
    private fun playStartOver(choice: StartOver, streams: GameStreams?, position: Long) {
        val selected = owner(choice.archive) ?: return
        val item = choice.item(selected.allowHttp, System.currentTimeMillis()) ?: run { briefNotice("Catch-up is unavailable for this channel"); return }
        startOverStreams = streams
        closeDetails(); playOnDemand(item.copy(playlistId = selected.id), position, choice)
    }
    /** The archive ran out: ask for the rest up to the new live edge, or go live once nearly caught up. */
    private fun continueStartOver() {
        val playing = startOver ?: return; val now = System.currentTimeMillis()
        // Where playback got to, not where the request was meant to end: a provider can end an archive early.
        val reached = player.currentPosition.coerceAtLeast(0)
        if (playing.behind(reached, now) < StartOvers.CAUGHT_UP_MS) { goLive(); briefNotice("Caught up · Live"); return }
        playStartOver(playing.resumed(reached, now), startOverStreams, 0)
    }
    /**
     * A stall: the retry asks the provider for the archive from where playback reached. Asking for the same one again
     * played it from its beginning, minutes back (0.65.0 to 0.68.5), or sought in it and never resumed. True when it went
     * live instead, nearly caught up.
     */
    private fun resumeStartOverOnRetry(): Boolean {
        val playing = startOver ?: return false; val item = onDemand?.takeIf { it.kind == StartOvers.KIND } ?: return false
        if (demandPosition <= 0) return false
        val now = System.currentTimeMillis()
        if (playing.behind(demandPosition, now) < StartOvers.CAUGHT_UP_MS) { goLive(); briefNotice("Caught up · Live"); return true }
        val next = playing.resumed(demandPosition, now)
        val selected = owner(playing.archive) ?: return false
        val resumed = next.item(selected.allowHttp, now) ?: return false
        Diagnostics.action("From start: resuming the archive ${demandPosition / 1000} s in")
        startOver = next; onDemand = resumed.copy(playlistId = item.playlistId); playbackUrl = resumed.url; demandPosition = 0
        return false
    }
    /** Back to the broadcast at its live edge, full screen, with the game's other streams still known. */
    private fun goLive() {
        val playing = startOver ?: return; val streams = startOverStreams
        val live = guide.channels.firstOrNull { it.id == playing.live.id && it.url == playing.live.url } ?: playing.live
        saveDemandProgress(); demandControls.visibility = View.GONE
        library.dismiss(); retryPanel.visibility = View.GONE
        watchingSports = streams
        tune(live); showGuide(false)
    }
    private fun playbackDiagnostics(): String {
        val format = player.videoFormat
        fun rate(value: Float) = if (value.isFinite() && value > 0) "%.2f".format(java.util.Locale.US, value) else "unknown"
        val evidence = if (format == null) "" else "\n${format.sampleMimeType?.removePrefix("video/").orEmpty()} · Input ${rate(sourceVideoFrames.rate(playbackToken))} · Declared ${rate(format.frameRate)} · Decoder ${rate(decoderFrameRate)} · Display samples ${rate(measuredFrameRate)} fps · $scanEvidence · ${current?.let { videoInfo[it.id]?.evidence }.orEmpty()}"
        val transport = if (player.currentManifest is androidx.media3.exoplayer.hls.HlsManifest) "HLS" else if (playbackUrl.substringBefore('?').endsWith(".ts", true)) "TS" else "Stream"
        val health = "\n$transport · Buffer ${"%.1f".format(java.util.Locale.US, player.totalBufferedDuration.coerceAtLeast(0) / 1000.0)} s · $playbackRebuffers stalls · $playbackLoadErrors load errors · $playbackReconnects reconnects"
        val presentation = "Video · ${decoderLabel()} · $playbackDroppedFrames dropped frames this playback attempt\nDisplay ${rate(frameRates.displayRefreshRate)} Hz · Requested ${rate(frameRates.requestedRate)} fps · Matching ${if (frameRates.enabled) "on" else "off"}${if (streamer) "\nGoogle TV Streamer · video starts on a full restart frame · 25 and 30 fps request 50 and 60 Hz" else ""}"
        val audio = player.audioFormat
        return listOf(onDemand?.title ?: current?.name ?: "No stream playing", lastVideoInfo?.label().orEmpty(), evidence.trim(), health.trim(), presentation,
            audio?.let { "Audio · ${AudioOutput.name(it.sampleMimeType)} · ${it.channelCount.takeIf { count -> count > 0 } ?: "unknown"} channels" + audioRoute.takeIf { route -> route.isNotBlank() }?.let { route -> " · $route" }.orEmpty() }
                ?: unplayableAudio.takeIf { it.isNotBlank() }?.let { "Audio · none playing · $it, which this box cannot play" }.orEmpty())
            .filter { it.isNotBlank() }.joinToString("\n\n")
    }
    private fun showDetails() {
        if (onDemand != null) { showDemandControls(); return }
        if (current == null) return
        handler.removeCallbacks(hideNowPlaying); nowPlaying.hide(immediate = true)
        suspendSportsOverlay()
        source?.let(playlistSearch::prepare)
        details.resumeImages(); refreshDetails(); root.bringChildToFront(details); details.visibility = View.VISIBLE; details.focusActions()
        if (details.checkingVod) { handler.removeCallbacks(updateVodDetails); handler.postDelayed(updateVodDetails, 1000) }
        handler.removeCallbacks(hideDetails); handler.postDelayed(hideDetails, 10000)
    }
    private fun closeDetails() {
        handler.removeCallbacks(hideDetails)
        handler.removeCallbacks(updateVodDetails)
        if (::details.isInitialized) { details.pauseImages(); details.visibility = View.GONE }
    }
    private fun configurePlaylists(next: List<Source>) {
        EventChannelNames.clear(); eventNamesAt = 0L; eventNamesKnown = false; savedEventNames = null
        store.saveSources(next); sources = next
        if (::playlists.isInitialized) playlists.configure(next)
        source = next.firstOrNull { it.id == source?.id && it.enabled } ?: next.firstOrNull { it.enabled }
        store.active = source?.id.orEmpty(); RefreshJobs.configure(this, next)
    }
    private fun setPlaylistEnabled(selected: Source, enabled: Boolean) {
        flushVideoReadings(); cacheEpg.run()
        val replacement = selected.copy(enabled = enabled)
        configurePlaylists(sources.map { if (it.id == selected.id) replacement else it })
        if (!::playlists.isInitialized || source == null || guide.channels.isEmpty()) { if (source == null) clearRemovedPlaylist() else load(source!!); settingsPanel?.refresh(); return }
        stopSportsPrefetch(clear = true); ++sportsMatchEpoch; sportsMatchTask?.cancel(true); clearSportsPlayback()
        if (enabled) loadAdditionalPlaylist(replacement)
        else detachPlaylist(selected)
        enabledSources().filter { it.id != source?.id && it.id !in providerViews }.forEach { loadAdditionalPlaylist(it) }
        groupsForChannels = null; updateGroups(); applyFilter(); settingsPanel?.refresh()
    }
    private fun detachPlaylist(selected: Source) {
        restoringProgrammes.remove(selected.id)
        playlistVersions[selected.id] = (playlistVersions[selected.id] ?: 0) + 1
        providerViews.remove(selected.id); providerOrders.remove(selected.id); playlistMetadata.remove(selected.id); playlistLoading.remove(selected.id); playlistFilters.remove(selected.id)
        val removed = guide.channels.filter { playlistId(it) == selected.id }; val keys = removed.map(guide::key).toSet()
        guide = Guide(guide.channels.filter { playlistId(it) != selected.id }, guide.programmes.filterKeys { it !in keys }, providerOrders[source?.id].orEmpty())
        favorites = favorites.filterNot { playlists.belongs(selected, it) }.toSet()
        videoInfo.keys.removeAll { playlists.belongs(selected, it) }
        unavailable = UnavailableChannels(unavailable.snapshot().filterKeys { !playlists.belongs(selected, it) }.toMutableMap())
        if (browsePlaylist == selected.id) { browsePlaylist = source?.id; group = null }
        if (current?.let { playlistId(it) == selected.id } == true || onDemand?.playlistId == selected.id) {
            saveDemandProgress(); onDemand = null; current = null; cancelPlaybackCallbacks(); playbackToken++; expectedMediaId = ""; player.stop(); multiview.close()
            guide.channels.firstOrNull { !it.media }?.let { tune(it) }
        }
        multiview.removePlaylist(selected.id)
        focused = guide.channels.firstOrNull { it.id == focused?.id }
        syncReplayDiscovery()
    }
    private fun editSource(existing: Source?, prefill: PhoneSetupResult? = null) = SourceDialog.show(this, existing, { selected ->
        existing?.let(store::bindProvider)
        runCatching { val next = if (existing == null) sources + selected else sources.map { if (it.id == selected.id) selected else it }; configurePlaylists(next) }
            .onSuccess {
                existing?.let { library.invalidateProvider(it.id) }
                if (settingsPanel?.opened == true) closeSettings()
                onboarding?.playlistAdded()
                if (existing != null || !::playlists.isInitialized || guide.channels.isEmpty()) source?.let { load(it, force = existing != null && it.id == selected.id) }
                else { stopSportsPrefetch(clear = true); loadAdditionalPlaylist(selected, force = true); updateGroups() }
            }.onFailure { notice("Could not save", "Android could not securely save this source. Try again.") }
    }, { removed ->
        if (source?.id == removed.id) { handler.removeCallbacks(saveVideoReadings); videoSavePending = false }
        runCatching {
            flushVideoReadings(); cacheEpg.run(); configurePlaylists(sources.filterNot { it.id == removed.id })
            // Cancel catalog producers before deleting their files so a late import cannot recreate them.
            library.invalidateProvider(removed.id)
            cacheWrites.execute { store.removeCache(removed) }
        }
            .onSuccess {
                if (settingsPanel?.opened == true) closeSettings()
                if (source == null) clearRemovedPlaylist() else { detachPlaylist(removed); updateGroups(); applyFilter() }
            }.onFailure { notice("Could not remove", "Android could not update source storage. Try again.") }
    }, prefill, { onboarding?.playlistCancelled() })
    /** Deleting the last source must also clear VOD/resume and every source-owned callback. */
    private fun clearRemovedPlaylist() {
        stopSportsPrefetch(clear = true); clearSportsPlayback()
        ++generation; ++mergeEpoch; deferredRefresh = null; refreshRetryAt = 0L
        handler.removeCallbacks(saveVideoReadings); videoSavePending = false
        importTask?.cancel(true); cancelPlaybackCallbacks(); cancelEpgSave(); handler.removeCallbacks(fetchVisibleEpg)
        handler.removeCallbacks(demandTick); handler.removeCallbacks(hideDemandControls); handler.removeCallbacks(filterSearch)
        ++sportsMatchEpoch; sportsMatchTask?.cancel(true); pendingSportsTune = null
        ++sportsEpoch; sportsTask?.cancel(true); sportsComputing = false; sportsDirty = false
        handler.removeCallbacks(renderSports); handler.removeCallbacks(pollLiveSports); handler.removeCallbacks(retryLiveSports); sportsRenderPending = false
        library.dismiss(); multiview.close(); voiceInput.stop(); voiceSearchPending = false; closeDetails(); dismissGameReminder()
        onDemand = null; demandPosition = 0; demandPaused = false; demandSubtitleMode = null; demandControls.visibility = View.GONE
        playbackToken++; firstFrame = false; hasPlayedChannel = false; expectedMediaId = ""; playbackUrl = ""; pausedPlayback = null
        player.stop(); player.clearMediaItems(); frameRates.clear()
        source = null; store.active = ""; current = null; focused = null; lastWorkingChannel = null; lastVideoInfo = null
        favorites = emptySet(); favoritesOnly = false; group = null; query = ""
        filters = GuideFilters(); sportsFilters = GuideFilters(); videoInfo.clear(); unavailable = UnavailableChannels(); workingUrls.clear(); guideTimeline.clear()
        guideSearch.hideKeyboard(); guideSearch.visibility = View.GONE; guideSearch.setQuery("")
        epgWanted = emptyList(); epgCheckedAt.clear(); epgDepth.clear(); epgErrors.clear()
        guide = Guide.EMPTY; sportsVisible = false; sportsChannels = emptyList(); selectedGame = null; sportsResults = null; watchingSports = null; sportsReplayGame = null; replayCache.clear(); sportsForcedEpg.clear()
        listOf(loadingPanel, playbackLoading, retryPanel, refreshBar).forEach { it.visibility = View.GONE }
        updateGroups(); applyFilter(); showGuide(true); status.text = "Add a playlist in Settings to start watching"
    }
    private fun playbackMenu() { clearSportsPlayback(); openSettings() }
    private fun openSettings() {
        clearGuideSearch()
        if (::demandControls.isInitialized) demandControls.visibility = View.GONE
        val existing = settingsPanel
        if (existing?.opened == true) { existing.focusNavigation(); return }
        suspendSportsOverlay()
        settingsReturnGuide = guideVisible; settingsReturnLibrary = library.opened; ++focusEpoch; handler.removeCallbacks(backHold)
        showGuide(false); nowPlaying.hide(immediate = true); previewCaption.visibility = View.GONE
        val panel = existing ?: SettingsPanel(this, ::renderSettingsPage, ::closeSettings).also { settingsPanel = it; it.setPadding(dp(if (store.hiddenDock) 28 else DOCK_INSET_DP), dp(24), dp(24), dp(24)); it.leaveNavigation = { settingsButton.requestFocus() }; root.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        root.bringChildToFront(panel)
        showNavigation("settings")
        panel.background = GuideTheme.settingsBackground(store.guideOpacity)
        panel.open(listOf("Playlists", "Servers", "Local channels", "Playback", "Theme", "Guide", "Categories", "Sports", "Updates", "About Spare", "Open-source licenses", "Exit Spare"))
        syncScoreStrip()
    }
    private fun closeSettings() {
        val fromSports = settingsFromSports && sportsVisible
        hideSettings()
        if (settingsReturnLibrary && library.opened) { root.bringChildToFront(library.panel); showNavigation(if (library.browsingCatchup) "guide-mode" else "library"); library.panel.focusToolbar() } else showGuide(settingsReturnGuide)
        if (fromSports && guideVisible) { ++focusEpoch; if (!store.sportsLeaguesChosen) store.sportsLeagues = OnboardingPanel.DEFAULT_LEAGUES; sportsPanel.settingsButton.requestFocus() }
        else if (settingsReturnGuide) { ++focusEpoch; if (store.hiddenDock) focusChannel() else settingsButton.requestFocus() }
    }
    private fun renderSettingsPage(page: String) {
        val panel = settingsPanel ?: return
        if (page != "Theme") themeEditor = null
        if (page != "Local channels") localEditor = null
        val parent = when (page) {
            "Surround sound", "Audio track", "Subtitles", "Stream format", "Playback diagnostics", "Temporarily hidden channels" -> "Playback"
            "Leagues", "Your teams", "Stream quality", "Sports stream recovery", "Score delay", "Overlay position", "Hide after", "Saved reminders" -> "Sports"
            "Developer tools" -> "Playback diagnostics"
            "Performance report" -> "About Spare"
            "Guide video", "Navigation dock", "Time format" -> "Guide"
            "Category order" -> "Categories"
            else -> null
        }
        panel.onDetailBack(parent?.let { { renderSettingsPage(it); panel.focusOption(page) } })
        fun refresh(focus: String? = null) {
            if (parent == null) panel.refresh(focus) else { renderSettingsPage(page); focus?.let(panel::focusOption) }
        }
        when (page) {
            "Playlists" -> {
                panel.page("Playlists", "Choose a playlist to update it, change its schedule, edit it or switch it off. Each one keeps itself up to date in the background. Logins stay encrypted on this TV.")
                sources.forEach { selected -> panel.link(selected.name, "Update it, change its schedule, edit it or switch it off.", playlistFreshness(selected), { if (!selected.enabled) "Off" else if (selected.id == source?.id) "Main playlist" else "On" }) { renderPlaylistPage(selected.id); panel.focusContent() } }
                panel.link("Add playlist", "M3U link or Xtream login") { editSource(null) }
            }
            "Servers" -> {
                panel.page("Servers", "Media servers for Library: a Jellyfin server, or a service that acts as one such as AIOStreams. A server becomes Library's main source; your playlists' movies and shows stay as a backup. Sign-ins stay encrypted on this TV.")
                jellyfinServers.forEach { server -> panel.link(server.name, "Library opens on its movies and shows. Allow HTTP links or remove it here.", value = { "Jellyfin" }) { renderJellyfinPage(server.id); panel.focusContent() } }
                if (jellyfinServers.isEmpty()) panel.link("Add Jellyfin server", "Sign in with a Quick Connect code approved on your phone. Library then opens on the server's movies and shows.") { renderJellyfinAdd(); panel.focusContent() }
            }
            "Local channels" -> {
                panel.page(page, "Enter a U.S. city or state. Matches update automatically from your playlist; location stays on this device.", wide = true)
                val editor = LocalChannelsEditor(this, store.localLocation, { value ->
                    store.localLocation = value; localLineup = null; requestLocalMatches(); if (localOnly) applyFilter()
                }, { localOnly = true; favoritesOnly = false; group = null; sportsVisible = false; closeSettings(); applyFilter(); showGuide(true) }, { localStations }, localWorker)
                localEditor = editor; panel.custom(editor, 540); requestLocalMatches(); editor.updateMatches(localIds.size, localLoading)
            }
            "Playback" -> {
                panel.page(page, "Player controls for live TV, catch-up, movies and series. Changes keep this settings surface open.")
                fun open(title: String, help: String = "", value: () -> String = { "" }) = panel.link(title, help, value = value) { renderSettingsPage(title); panel.focusContent() }
                panel.action("Sleep timer", "Stops playback after a while. Select to change.", { SleepTimer.label(sleepAt, System.currentTimeMillis()) }) { setSleepTimer(SleepTimer.next(sleepAt, System.currentTimeMillis())) }
                panel.heading("Picture")
                panel.toggle("Frame-rate matching", { "Match the TV refresh rate to the current stream. Your TV may briefly go black when changing modes. Off leaves display timing to Android." + if (!store.frameRateMatching && store.frameRateMatchingStalled) "\n\nSpare switched it off after the picture kept stalling with it on." else "" }, { store.frameRateMatching }) {
                    store.frameRateMatching = !store.frameRateMatching; frameRates.enabled = store.frameRateMatching
                    if (store.frameRateMatching && !multiview.active) (if (onDemand != null) lastVideoInfo?.fps else videoInfo[current?.id]?.fps)?.let(frameRates::request)
                }
                panel.toggle("Tunneled playback", { "The TV’s video hardware times frames." + if (!store.tunneledPlayback && store.tunnelingFailed) "\n\nSpare switched it off after a playback problem with it." else "" }, { store.tunneledPlayback }) {
                    store.tunneledPlayback = !store.tunneledPlayback
                    if (current != null || onDemand != null) playAttempt(PlaybackPhase.RECONNECTING)
                }
                panel.heading("Sound and subtitles")
                open("Surround sound", "Send Dolby and DTS on to the TV or receiver, or decode them on this box.", { if (store.decodeAudioOnBox) "Decoded on this box" else "Sent on as is" })
                open("Audio track", "Choose the language or version you hear.")
                open("Subtitles", "Channel tracks, app defaults, size and style.")
                panel.heading("Streams")
                open("Stream format", "Auto tries the provider’s alternate transport format when a channel cannot open.", { playbackSource()?.let(store::streamFormat)?.let(::streamFormatLabel).orEmpty() })
                open("Temporarily hidden channels", "Channels hidden for 15 minutes after the provider said their stream was missing.")
                open("Playback diagnostics", "Current stream information and playback history.")
                panel.note("Live buffering adapts to available data. Sustained stalls reconnect automatically; OK offers other streams for recognized games.")
            }
            "Surround sound" -> {
                panel.page(page, "Where Dolby and DTS sound is decoded.")
                listOf("Sent on as is" to "The TV or receiver decodes Dolby and DTS.", "Decoded on this box" to "For a TV or soundbar that stays silent.").forEachIndexed { index, (label, help) -> panel.pick(label, help, { store.decodeAudioOnBox == (index == 1) }) {
                    if (store.decodeAudioOnBox != (index == 1)) {
                        store.decodeAudioOnBox = index == 1; AudioOutput.decodeOnBox = store.decodeAudioOnBox
                        if (current != null || onDemand != null) playAttempt(PlaybackPhase.RECONNECTING)
                    }
                } }
            }
            "Playback diagnostics" -> {
                panel.page(page, "Current stream information · Provider addresses and credentials are never shown.", wide = true)
                panel.note(playbackDiagnostics())
                panel.action("Refresh diagnostics") { refresh("Refresh diagnostics") }
                panel.action("Copy redacted playback report", "Local clipboard only · No provider addresses or credentials") {
                    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Spare playback report", playbackJournal.report(BuildConfig.VERSION_NAME)))
                    toast("Playback report copied")
                }
                panel.action("Clear playback history") { playbackJournal.clear(); refresh("Clear playback history") }
                panel.link("Developer tools") { renderSettingsPage("Developer tools"); panel.focusContent() }
                panel.note(playbackJournal.report(BuildConfig.VERSION_NAME))
            }
            "Developer tools" -> {
                panel.page(page, "Local measurements for playback and the guide. Leave off for normal viewing.")
                panel.toggle("Performance overlay", "Retune for decoder and settle timing.", { store.performanceOverlay }) { store.performanceOverlay = !store.performanceOverlay; syncPerformanceOverlay() }
            }
            "Guide" -> {
                panel.page(page, "How the guide behaves. Colors, fonts, spacing and opacity are in Theme.")
                fun open(title: String, help: String, value: () -> String) = panel.link(title, help, value = value) { renderSettingsPage(title); panel.focusContent() }
                panel.heading("Browsing")
                panel.toggle("Switch categories on highlight", "Show a category’s channels as you move over it. Off waits for OK.", { store.guideAutoCategories }) { store.guideAutoCategories = !store.guideAutoCategories; cancelCategoryPreview() }
                panel.toggle("Open channels full screen", "OK plays full screen. Off previews first; select again for full screen.", { store.guideOpenFullscreen }) { store.guideOpenFullscreen = !store.guideOpenFullscreen }
                panel.toggle("Loop guide channels", "The last channel wraps to the first. Off stops at either end.", { store.guideLoopChannels }) { store.guideLoopChannels = !store.guideLoopChannels }
                panel.toggle("Fast scrolling", "Holding Up or Down speeds up after a second. Off moves one channel at a time.", { store.guideFastScroll }) { store.guideFastScroll = !store.guideFastScroll }
                panel.toggle("Navigation sound", "A quiet tick as the cursor moves.", { store.navigationSound }) { store.navigationSound = !store.navigationSound }
                panel.heading("Search")
                panel.toggle("Start voice search automatically", "Listen when you open Search. Turn off to start with the text field and use Voice when you want it.", { store.autoVoiceSearch }) {
                    store.autoVoiceSearch = !store.autoVoiceSearch
                    if (store.autoVoiceSearch) store.voicePermissionAsked = false
                }
                panel.heading("Appearance")
                open("Guide video", "Where the channel plays while the guide is open.", { if (store.smallPreview) "Small preview" else "Behind the guide" })
                open("Navigation dock", "Whether the main menu stays on screen.", { if (store.hiddenDock) "Hidden" else "Always open" })
                open("Time format", "The clock used throughout the guide, channel details and Sports.", { if (store.clock24) "24 hour" else "12 hour" })
                panel.heading("Searches")
                panel.action("Clear recent searches", "Recent searches are saved only on this TV.", { if (store.recentSearches.isEmpty()) "None saved" else "${store.recentSearches.size} saved" }) { store.recentSearches = emptyList(); searchPanel.recent = emptyList() }
            }
            "Guide video" -> {
                panel.page(page, "Where the channel plays while the guide is open.")
                listOf("Behind the guide" to "The channel fills the screen behind it.", "Small preview" to "The channel plays in a box at the top right.").forEachIndexed { index, (label, help) -> panel.pick(label, help, { store.smallPreview == (index == 1) }) { store.smallPreview = index == 1; appearanceChanged() } }
            }
            "Navigation dock" -> {
                panel.page(page, "Left or Back from categories opens the main menu. Right returns to your current screen; OK opens an item.")
                listOf("Hidden dock", "Always open").forEachIndexed { index, label -> panel.pick(label, chosen = { store.hiddenDock == (index == 0) }) { store.hiddenDock = index == 0; applyDockPreference() } }
            }
            "Leagues" -> renderLeagues(panel)
            "Your teams" -> renderTeamLeagues(panel)
            "Stream quality" -> renderSportsQuality(panel)
            "Score delay" -> renderScoreDelay(panel)
            "Saved reminders" -> renderReminders(panel)
            "Overlay position" -> {
                panel.page(page, "The edge of the screen the games bar sits on.")
                listOf("Top", "Bottom").forEach { position -> panel.pick(position, chosen = { store.scoreOverlayPosition == position }) { store.scoreOverlayPosition = position; syncScoreStrip() } }
            }
            "Hide after" -> {
                panel.page(page, "How long the games bar stays without a button press.")
                listOf(5, 8, 15, 30, 60, 0).forEach { seconds -> panel.pick(hideAfterLabel(seconds), if (seconds == 0) "Stays until you press Back." else "", { store.gamesBarHideSeconds == seconds }) { store.gamesBarHideSeconds = seconds; syncScoreStrip() } }
            }
            "Sports stream recovery" -> {
                panel.page(page, "When a matched live game keeps buffering, switch to another confirmed feed from the saved results. Uses one player; no stream probes. Disabled during multiview and on-demand playback. At most three recovery rounds in ten minutes; failed feeds are not revisited.")
                panel.toggle("Automatic switching", on = { store.sportsAutoFailover }) { store.sportsAutoFailover = !store.sportsAutoFailover; sportsRecovery.pause() }
                panel.heading("Buffering before switching")
                listOf(10, 15, 20, 30).forEach { seconds -> panel.pick("$seconds seconds", chosen = { store.sportsFailoverSeconds == seconds }) { store.sportsFailoverSeconds = seconds; sportsRecovery.pause() } }
            }
            "Categories" -> {
                panel.page(page, "Choose which provider categories appear in your guide. Presets use the provider’s country/language labels.")
                panel.link("Category order", value = { source?.let { if (store.usaFirst(it)) "USA first" else "Provider order" }.orEmpty() }) { renderSettingsPage("Category order"); panel.focusContent() }
                CategoryPresets.names.forEachIndexed { index, label -> panel.action(label) {
                    if (index == 4) { renderCategoryChoices(); panel.focusContent() }
                    else { val chosen = if (index == 0) emptySet() else CategoryPresets.select(providerGroups, index); if (index > 0 && chosen.isEmpty()) panel.note("No matching labels. Choose categories manually.") else { saveFilters(filters.copy(groups = chosen)); refresh(label) } }
                } }
            }
            "Category order" -> {
                panel.page(page, "Provider order is preserved within each region.")
                val selected = source
                if (selected == null) panel.note("Add a playlist first.") else listOf("Provider order", "USA first").forEachIndexed { index, label -> panel.pick(label, chosen = { store.usaFirst(selected) == (index == 1) }) { store.setUsaFirst(selected, index == 1); groupsForChannels = null; updateGroups() } }
            }
            "Theme" -> {
                panel.page("Theme studio", "Choose a quick preset, or open Advanced to edit every detail. Changes save automatically.", wide = true)
                val editor = ThemeEditor(this, store, { if (!closed) appearanceChanged() }, { panel.focusNavigation() })
                themeEditor = editor; panel.custom(editor, 390)
            }
            "Time format" -> {
                panel.page(page, "Use the same clock format throughout the guide, channel details, and Sports.")
                listOf("12 hour · 7:30 PM", "24 hour · 19:30").forEachIndexed { index, label -> panel.pick(label, chosen = { store.clock24 == (index == 1) }) {
                    store.clock24 = index == 1; GuideClock.use24Hour = store.clock24; updateTimes(); adapter.refreshRows(); if (details.isVisible) refreshDetails(); scheduleSports()
                } }
            }
            "Audio track" -> {
                panel.page(page, onDemand?.title ?: current?.name ?: "Play a channel to choose its audio track.")
                panel.action("Automatic") { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO).setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).build() }
                // Every track in words. One this box cannot play says so rather than being left out; the playing one says how its sound leaves the box.
                player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { group -> for (index in 0 until group.length) {
                    val format = group.getTrackFormat(index); val label = AudioOutput.describe(format).ifBlank { "Track ${index + 1}" }
                    if (!group.isTrackSupported(index)) { panel.action(label, caption = "This box can’t play it") {}; continue }
                    val playing = group.isTrackSelected(index)
                    panel.pick(label, if (playing) audioRoute.replaceFirstChar { it.uppercase() } else "", { playing }) { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).build(); refresh(label) }
                } }
            }
            "Subtitles" -> renderCaptionSettings()
            "Sports" -> renderSportsSettings(panel)
            "Updates" -> { panel.page(page, "Spare ${BuildConfig.VERSION_NAME}. Updates are downloaded from verified GitHub releases. Android may request installation permission or confirmation.", wide = true); panel.action(availableUpdate?.let { "Update $it" } ?: "Check for updates") { updater.offer() }
                whatsNewReleases().takeIf { it.isNotEmpty() }?.let { notes -> panel.note("What's new"); panel.scrollingNote(WhatsNew.text(notes), "whats-new") } }
            "Stream format" -> {
                panel.page(page, "Auto tries the provider’s alternate transport format when a channel cannot open.")
                val selected = playbackSource()
                if (selected?.kind != "xtream") panel.note("Available for Xtream playlists.") else STREAM_FORMATS.forEach { (format, label) -> panel.pick(label, chosen = { store.streamFormat(selected) == format }) { store.setStreamFormat(selected, format); if (onDemand == null) current?.let(::tune) } }
            }
            "Temporarily hidden channels" -> { panel.page(page, "${unavailable.snapshot().size} channels are temporarily hidden after confirmed missing-stream responses. They return automatically after 15 minutes."); panel.action("Restore channels") { unavailable.clear(); saveUnavailable(); applyFilter(); refresh() } }
            "Refresh playlist & guide" -> { source?.let { renderPlaylistPage(it.id) } ?: panel.page(page, "Add a playlist first.") }
            "About Spare" -> {
                panel.page("Spare ${BuildConfig.VERSION_NAME}", "A minimal, free, open-source IPTV player. MIT License · github.com/mot1us/spare")
                panel.note("Watching: OK details · Left previous · Hold Left programmes, Left again channels · Back guide\nGuide: Right later · Left earlier / categories · Back live now\nHold OK favorite · Hold Back full screen\n\nNo app accounts, ads, or analytics. Your credentials and guide cache stay in encrypted app storage.")
                panel.link("Performance report", "What Spare was doing when it felt slow.") { renderSettingsPage("Performance report"); panel.focusContent() }
                panel.code("Support Spare", "Spare is free. To support it, scan this code or visit\nko-fi.com/mot1us", SUPPORT_LINK)
            }
            "Performance report" -> {
                panel.page(page, "What Spare was doing when it felt slow. Reproduce the slowdown, then open this page. Press Down to scroll through the report. Nothing here leaves this TV.", wide = true)
                panel.action("Start over") { Diagnostics.reset(); debugVideoOutput?.reset(); renderSettingsPage("Performance report"); panel.focusContent() }
                val videoOutput = debugVideoOutput?.lines().orEmpty()
                val videoSummary = if (videoOutput.isEmpty()) "" else videoOutput.joinToString("\n", prefix = "Video output by screen (decoder counters)\n", postfix = "\n\n")
                val loads = loadTimes().takeIf { it.isNotBlank() }?.let { "Loading times\n$it\n\n" }.orEmpty()
                val catchup = Catchup.report(guide.channels).takeIf { it.isNotBlank() }?.let { "$it\n\n" }.orEmpty()
                val exits = LastExit.report(this).takeIf { it.isNotBlank() }?.let { "$it\n\n" }.orEmpty()
                panel.scrollingNote(exits + videoSummary + loads + catchup + Diagnostics.report() + "\n\nDown scrolls this report.", "performance-report")
            }
            "Open-source licenses" -> { panel.page(page, "", wide = true); panel.note(listOf("NOTICES.txt", "MIT.txt", "Apache-2.0.txt", "LGPL-2.1.txt").joinToString("\n\n") { assets.open("licenses/$it").bufferedReader().use { reader -> reader.readText() } }) }
            "Exit Spare" -> { panel.page(page, "Close the player."); panel.action("Exit Spare") { finish() } }
        }
    }
    private fun streamFormatLabel(format: String) = STREAM_FORMATS.firstOrNull { it.first == format }?.second ?: format
    private fun refreshSummary(selected: Source): String {
        fun saved(value: Long) = if (value <= 0) "not yet" else GuideClock.sportsDate(value)
        return (if (PlaylistRefresh.running(selected.id)) PlaylistRefresh.stage(selected.id) + "\n" else "") +
            "Channel list updated: ${saved(store.playlistRefreshed(selected))}\nTV guide updated: ${saved(store.epgRefreshed(selected))}" +
            store.refreshError(selected).takeIf { it.isNotBlank() }?.let { if (RefreshPolicy.onlyGuideLink(it)) "\n$it" else "\nLast update failed · $it · The saved channels and guide are kept." }.orEmpty()
    }
    /** Load timings for Settings › About Spare › Performance report (they used to crowd each playlist's page). */
    private fun loadTimes(): String =
        (Timings.summary(listOf("Channels", "Saved guide", "Decrypt lineup", "Parse lineup", "Decrypt epg", "Parse guide")).takeIf { it.isNotBlank() }?.let { "\nLast start: $it" }.orEmpty() +
            Timings.summary(listOf("All movies", "All series", "Category list", "First titles", "Category", "Movie details", "Series info")).takeIf { it.isNotBlank() }?.let { "\nProvider replies: $it" }.orEmpty() +
            LibraryFrames.summary()?.let { "\nLibrary frames (last visit): $it" }.orEmpty()).trimStart()
    /** One line under a playlist's name in Settings › Playlists: how fresh it is. */
    private fun playlistFreshness(selected: Source): String {
        val last = store.playlistRefreshed(selected); val age = System.currentTimeMillis() - last
        val fresh = when {
            PlaylistRefresh.running(selected.id) -> "Updating now…"
            store.refreshError(selected).let { it.isNotBlank() && !RefreshPolicy.onlyGuideLink(it) } -> "Last update failed · saved channels kept"
            last <= 0 -> "Not updated yet"
            age < 3600000L -> "Updated in the last hour"
            age < 86400000L -> "Updated ${age / 3600000L} h ago"
            else -> "Updated ${age / 86400000L} d ago"
        }
        return fresh + if (RefreshPolicy.onlyGuideLink(store.refreshError(selected))) " · Guide link unavailable" else ""
    }
    private fun updateScheduleDetail(hours: Int, onLaunch: Boolean) = RefreshPolicy.label(hours) + if (onLaunch) " · at start" else ""
    /** A playlist's own page: everything about one playlist in one place, as TiviMate and other IPTV players lay it out. */
    /** Each Quick Connect attempt; leaving the page or starting again stops the previous one asking the server. */
    private var jellyfinSignIn = 0
    private fun renderJellyfinAdd(typed: String = "", status: String = "") {
        val panel = settingsPanel ?: return
        ++jellyfinSignIn
        panel.page("Add Jellyfin server", "")
        panel.onDetailBack { ++jellyfinSignIn; renderSettingsPage("Servers"); panel.focusOption("Add Jellyfin server") }
        panel.note("Sign in with Quick Connect: Spare shows a code, and you approve it on a phone or computer that is signed in to the server. Your password never goes into Spare.")
        fun getCode(text: String) {
            panel.hideKeyboard()
            val url = Jellyfin.address(text)
            if (url.isBlank()) { renderJellyfinAdd(text, "Enter the server's address first."); return }
            // New servers allow plain HTTP links like new playlists do; an http:// address has to.
            val http = true
            renderJellyfinAdd(url, "Contacting the server…")
            val waiting = jellyfinSignIn
            imports.execute {
                val started = runCatching { Jellyfin.info(url, http).also { if (!it.quickConnect) throw IllegalStateException() } to Jellyfin.startQuickConnect(url, http) }
                handler.post {
                    if (waiting != jellyfinSignIn || isFinishing) return@post
                    started.onSuccess { (info, code) -> showJellyfinCode(url, http, info, code) }
                        .onFailure { renderJellyfinAdd(url, if (it is IllegalStateException) "Quick Connect is off on this server. Turn it on in the server's settings, then try again." else "Could not reach the server · ${SourceErrors.message(it)}") }
                }
            }
        }
        lateinit var address: android.widget.EditText
        address = panel.input("Server address", typed, "https://jellyfin.example.com", address = true) { getCode(address.text.toString()) }
        if (status.isNotEmpty()) panel.note(status, "jellyfin-status")
        panel.action("Get a code", "Asks the server for a Quick Connect code.") { getCode(address.text.toString()) }
    }
    private fun showJellyfinCode(url: String, http: Boolean, info: Jellyfin.Info, code: Jellyfin.Code) {
        val panel = settingsPanel ?: return
        val attempt = ++jellyfinSignIn
        panel.page("Add ${info.name}", "")
        panel.onDetailBack { ++jellyfinSignIn; renderJellyfinAdd(url) }
        panel.note("On a phone or computer signed in to ${info.name}, open Quick Connect and enter this code:")
        panel.code(code.code, "Quick Connect code for ${info.name}. Spare signs in once you approve it.", url)
        panel.large(code.code.chunked(3).joinToString(" "), "jellyfin-code")
        panel.note("Waiting for approval…", "jellyfin-waiting")
        panel.action("Cancel", "Stop waiting for this code.") { ++jellyfinSignIn; renderJellyfinAdd(url) }
        val began = System.currentTimeMillis()
        fun poll() {
            imports.execute {
                val approved = runCatching { Jellyfin.approved(url, http, code) }.getOrDefault(false)
                val server = if (approved) runCatching { Jellyfin.signIn(url, http, code, info.name) } else null
                handler.post {
                    if (attempt != jellyfinSignIn || isFinishing) return@post
                    when {
                        server?.isSuccess == true -> {
                            jellyfinServers = (jellyfinServers + server.getOrThrow()).take(1); store.saveJellyfinServers(jellyfinServers)
                            jellyfinChanged(); Diagnostics.action("Jellyfin server added")
                            ++jellyfinSignIn; renderJellyfinPage(jellyfinServers.first().id, signedIn = true); panel.focusContent()
                        }
                        server != null -> renderJellyfinAdd(url, "The server approved the code but did not sign Spare in · ${SourceErrors.message(server.exceptionOrNull()!!)}")
                        System.currentTimeMillis() - began > 5 * 60000L -> renderJellyfinAdd(url, "The code expired. Get a new one.")
                        else -> handler.postDelayed({ if (attempt == jellyfinSignIn) poll() }, 3000)
                    }
                }
            }
        }
        poll()
    }
    private fun jellyfinChanged() { library.jellyfinChanged(); library.prefetchServerHome() }
    private fun renderJellyfinPage(id: String, signedIn: Boolean = false) {
        val panel = settingsPanel ?: return
        val server = jellyfinServers.firstOrNull { it.id == id } ?: run { renderSettingsPage("Servers"); return }
        panel.page(server.name, "")
        panel.onDetailBack { renderSettingsPage("Servers"); panel.focusOption(server.name) }
        val saved = if (::library.isInitialized) runCatching { library.tvWatchlist().size }.getOrDefault(0) else 0
        panel.note(if (signedIn) "Signed in. Library now opens on ${server.name}." + (if (saved > 0) " Copy your TV Watchlist to keep your ${counted(saved, "saved title")} there too." else "")
            else "Library Home shows this server’s Continue watching and Favorites. In Movies or Series, choose All sources or filter by this server or a playlist.")
        if (saved > 0) panel.action("Copy TV Watchlist", "Adds the ${counted(saved, "movie or series", "movies and series")} saved on this TV to Favorites on ${server.name}. The TV's Watchlist stays as it is.") {
            if (copyingWatchlist) { toast("Still copying your Watchlist…"); return@action }
            copyingWatchlist = true; toast("Copying your Watchlist to ${server.name}…")
            library.copyWatchlist(server) { result ->
                copyingWatchlist = false
                result.onSuccess { (added, missing) ->
                    val left = missing.size.takeIf { it > 0 }?.let { " · ${counted(it, "title")} not found on the server" }.orEmpty()
                    Toast.makeText(this, "Added ${counted(added, "title")} to Favorites on ${server.name}$left", Toast.LENGTH_LONG).show()
                }.onFailure { Toast.makeText(this, "Could not copy your Watchlist · ${SourceErrors.message(it)}", Toast.LENGTH_LONG).show() }
            }
        }
        panel.toggle("Allow HTTP links", "Lets versions on plain HTTP addresses play. Turn off if every link from this server uses HTTPS.", { jellyfinServers.firstOrNull { it.id == id }?.allowHttp == true }) {
            jellyfinServers = jellyfinServers.map { if (it.id == id) it.copy(allowHttp = !it.allowHttp) else it }; store.saveJellyfinServers(jellyfinServers)
        }
        panel.action("Remove server", "Signs Spare out of this server on this TV. Approve a new code to add it again.") {
            jellyfinServers = jellyfinServers.filter { it.id != id }; store.saveJellyfinServers(jellyfinServers)
            jellyfinChanged(); Diagnostics.action("Jellyfin server removed")
            renderSettingsPage("Servers"); panel.focusOption("Add Jellyfin server")
        }
    }
    private fun renderPlaylistPage(id: String, focus: String? = null) {
        val panel = settingsPanel ?: return
        val selected = sources.firstOrNull { it.id == id } ?: run { renderSettingsPage("Playlists"); panel.focusContent(); return }
        val policy = store.refreshPolicy(selected); val main = selected.id == source?.id
        panel.page(selected.name, "")
        panel.onDetailBack { renderSettingsPage("Playlists"); panel.focusOption(selected.name) }
        panel.note(refreshSummary(selected), "refresh-status:${selected.id}")
        panel.action("Update now", "Download the channel list and TV guide again. What you're watching keeps playing.") { refreshCurrent(selected); renderPlaylistPage(id, "Update now") }
        panel.toggle("Use this playlist", "Shows it in the Guide, Search and Sports. Off hides it everywhere.", { sources.firstOrNull { it.id == id }?.enabled == true }) { setPlaylistEnabled(selected, !selected.enabled); renderPlaylistPage(id, "Use this playlist") }
        if (selected.enabled && !main) panel.action("Make main playlist", "The guide opens on it and lists its categories first") { closeSettings(); load(selected) }
        if (selected.enabled) panel.action("Browse channels", "Open the Guide on this playlist’s channels.") { closeSettings(); browsePlaylist = selected.id; group = null; favoritesOnly = false; localOnly = false; sportsVisible = false; applyFilter(); showGuide(true); focusChannel() }
        panel.link("Channel list updates", "How often Spare downloads the channels and categories.", value = { updateScheduleDetail(policy.playlistHours, policy.playlistOnLaunch) }) { renderUpdateSchedule(id, epg = false); panel.focusContent() }
        panel.link("TV guide updates", "How often Spare downloads the programme listings.", value = { updateScheduleDetail(policy.epgHours, policy.epgOnLaunch) }) { renderUpdateSchedule(id, epg = true); panel.focusContent() }
        panel.action("Connection limit", "How many streams your provider allows at once. Not set plays up to four in Multiview. Select to change.", { if (selected.maxStreams == 0) "Not set" else "${selected.maxStreams} at once" }) {
            configurePlaylists(sources.map { if (it.id == selected.id) selected.copy(maxStreams = (selected.maxStreams + 1) % 5) else it }); renderPlaylistPage(id, "Connection limit")
        }
        panel.link("Edit or remove", "Name, address and login") { editSource(selected) }
        focus?.let(panel::focusOption)
    }
    private fun renderUpdateSchedule(id: String, epg: Boolean, focus: String? = null) {
        val panel = settingsPanel ?: return
        val selected = sources.firstOrNull { it.id == id } ?: return
        val policy = store.refreshPolicy(selected); val title = if (epg) "TV guide updates" else "Channel list updates"
        panel.page(title, if (epg) "How often Spare downloads ${selected.name}'s programme listings. Updates run in the background, even while the TV sleeps, and never interrupt what you're watching."
            else "How often Spare downloads ${selected.name}'s channels and categories, so new, renamed and removed ones show up. Updates run in the background and never interrupt what you're watching.")
        panel.onDetailBack { renderPlaylistPage(id, title) }
        fun set(value: RefreshPolicy, label: String) { store.setRefreshPolicy(selected, value); RefreshJobs.configure(this, sources); renderUpdateSchedule(id, epg, label) }
        val current = if (epg) policy.epgHours else policy.playlistHours; val standard = if (epg) RefreshPolicy.EPG_HOURS else RefreshPolicy.PLAYLIST_HOURS
        RefreshPolicy.intervals.forEach { hours ->
            val label = RefreshPolicy.label(hours)
            panel.pick(label, if (hours == standard) "The default." else "", { hours == current }) { set(if (epg) policy.copy(epgHours = hours) else policy.copy(playlistHours = hours), label) }
        }
        val launch = if (epg) policy.epgOnLaunch else policy.playlistOnLaunch
        panel.toggle("Also when Spare starts", "Updates every time Spare opens. When off, an overdue update still runs then.", { launch }) {
            set(if (epg) policy.copy(epgOnLaunch = !launch) else policy.copy(playlistOnLaunch = !launch), "Also when Spare starts")
        }
        focus?.let(panel::focusOption)
    }
    private fun renderCategoryChoices() {
        val panel = settingsPanel ?: return
        panel.page("Visible categories", "Changes apply immediately. Keep at least one category selected, or choose Show all.")
        panel.action("Show all") { saveFilters(filters.copy(groups = emptySet())); renderCategoryChoices(); panel.focusOption("Show all") }
        panel.choices(providerGroups.map { it.ifBlank { "Uncategorized" } }, { index -> filters.groups.isEmpty() || providerGroups[index] in filters.groups }) { index ->
            val name = providerGroups[index]
            val chosen = if (filters.groups.isEmpty()) providerGroups.toMutableSet() else filters.groups.toMutableSet()
            if (!chosen.add(name)) chosen.remove(name)
            if (chosen.isEmpty()) toast("Keep at least one category selected") else saveFilters(filters.copy(groups = if (chosen.size == providerGroups.size) emptySet() else chosen))
        }
    }

    private fun renderCaptionSettings() {
        val panel = settingsPanel ?: return
        panel.onDetailBack { renderSettingsPage("Playback"); panel.focusOption("Subtitles") }
        if (onDemand != null) {
            panel.page("Subtitles", "For ${onDemand?.title}. The app default applies to other on-demand titles.")
            panel.link("Subtitle appearance", value = { "${store.subtitleSize} · ${store.subtitleStyle}" }) { renderSubtitleAppearance(); panel.focusContent() }
            listOf(null to "Use app default", CaptionTracks.OFF to "Off", CaptionTracks.AUTO to "Automatic").forEach { (mode, label) -> panel.pick(label, chosen = { demandSubtitleMode == mode }) { setSubtitleMode(mode) } }
            CaptionTracks.choices(player.currentTracks).forEach { choice -> panel.pick(choice.label(), chosen = { demandSubtitleMode == choice.key }) { setSubtitleMode(choice.key) } }
            return
        }
        panel.page("Channel subtitles", current?.name?.let { "Saved for $it. App default applies to channels without an override." } ?: "Play a channel to choose its subtitles.")
        panel.link("Subtitle appearance", value = { "${store.subtitleSize} · ${store.subtitleStyle}" }) { renderSubtitleAppearance(); panel.focusContent() }
        if (current != null && source != null) {
            val channel = current!!
            fun saved() = (owner(channel) ?: source)?.let { store.channelCaptions(it, channel) }
            panel.pick("Use app default", chosen = { saved() == null }) { setSubtitleMode(null) }
            panel.pick("Off", chosen = { saved() == CaptionTracks.OFF }) { setSubtitleMode(CaptionTracks.OFF) }
            panel.pick("Automatic", chosen = { saved() == CaptionTracks.AUTO }) { setSubtitleMode(CaptionTracks.AUTO) }
            val tracks = CaptionTracks.choices(player.currentTracks)
            tracks.forEach { choice -> panel.pick(choice.label(), chosen = { saved() == choice.key }) { setSubtitleMode(choice.key) } }
            if (tracks.isEmpty() || tracks.all { it.compatibility }) panel.note("Automatic tries common embedded caption services. This programme must supply captions for them to appear.")
        }
        panel.link("App default", value = { if (store.captions) "Automatic" else "Off" }) { renderDefaultCaptionSettings(); panel.focusContent() }
    }
    private fun applySubtitleAppearance() { SubtitleAppearance.apply(video, store.subtitleSize, store.subtitleStyle); if (::multiview.isInitialized) multiview.appearance() }
    private fun renderSubtitleAppearance() {
        val panel = settingsPanel ?: return
        panel.onDetailBack { renderCaptionSettings(); panel.focusOption("Subtitle appearance") }
        panel.page("Subtitle appearance", "Shared by live TV, movies and series. Text tracks use your size and style; Image tracks are resized but retain their original lettering.")
        panel.heading("Size")
        SubtitleAppearance.sizes.keys.forEach { size -> panel.pick(size, chosen = { store.subtitleSize == size }) { store.subtitleSize = size; applySubtitleAppearance() } }
        panel.heading("Style")
        SubtitleAppearance.styles.forEach { style -> panel.pick(style, chosen = { store.subtitleStyle == style }) { store.subtitleStyle = style; applySubtitleAppearance() } }
    }
    private fun renderDefaultCaptionSettings() {
        val panel = settingsPanel ?: return
        panel.onDetailBack { renderCaptionSettings(); panel.focusOption("App default") }
        panel.page("Default subtitles · all channels", "Channels with their own subtitle preference keep that preference.")
        listOf("Off", "Automatic").forEachIndexed { index, label -> panel.pick(label, chosen = { store.captions == (index == 1) }) {
            val wasEnabled = captionsEnabled(); store.captions = index == 1; captionSawCue = false; captionScanCount = 0; cancelCaptionProbe(); applyCaptionPreference(); reconcileCaptions()
            if (!wasEnabled && captionsEnabled() && playingHls()) { saveDemandProgress(); playAttempt() }
        } }
    }
    private fun saveFilters(next: GuideFilters) {
        source?.let { store.setFilters(it, next); playlistFilters[it.id] = next }; filters = GuideFilters(groups = next.groups); group = null; applyFilter()
    }
    private fun sportsStreamFilters() = sportsFilters.copy(minHeight = 0, groups = filters.groups)
    private fun saveSportsFilters(next: GuideFilters) {
        sportsFilters = next.copy(minHeight = 0, groups = emptySet()); source?.let { store.setSportsFilters(it, sportsFilters) }
        sportsQualityChanged = true
        stopSportsPrefetch(clear = true); scheduleSports()
    }
    private fun renderSportsQuality(panel: SettingsPanel) {
        panel.page("Sports stream quality", "Watch Best ranks matching streams by resolution first. FPS preferences break ties at the same resolution. All qualities remain playable; playback readings take priority over provider metadata.")
        if (source == null) { panel.note("Add a playlist in Settings to save Sports quality preferences."); return }
        panel.action("Prefer 60 fps", "Prefer 59.94/60+ FPS among streams at the same resolution") { saveSportsFilters(GuideFilters(excludedFps = FrameRateFilter.sixtyOrBetter)) }
        val profile = sportsStreamFilters()
        val channels = guide.channels.filter { !it.media && (profile.groups.isEmpty() || it.group in profile.groups) }
        val known = channels.count { (it.quality(videoInfo[it.id])?.fps ?: 0f).let { rate -> rate.isFinite() && rate > 0f } }
        val resolutionKnown = channels.count { (it.quality(videoInfo[it.id])?.height ?: 0) > 0 }
        panel.note("${channels.size} channels · $resolutionKnown with known resolution · $known with known FPS", "quality-data-summary")
        panel.note("Resolution first: 4K, FHD, HD, then other available streams. FPS comes from provider metadata or normal playback; Spare never opens extra streams to check it. Missing FPS does not block Watch Best.")
        panel.heading("Frame rates you prefer at the same resolution")
        FrameRateFilter.choices.forEach { (rate, label) -> panel.toggle(label, on = { rate !in sportsFilters.excludedFps }) {
            val excluded = sportsFilters.excludedFps.toMutableSet(); if (!excluded.add(rate)) excluded.remove(rate)
            saveSportsFilters(sportsFilters.copy(excludedFps = excluded))
        } }
        panel.action("Reset stream quality") { saveSportsFilters(GuideFilters()) }
    }
    private fun configureAppearance() {
        GuideTheme.select(store.theme); GuideTheme.selectStyle(store.themeStyle)
        GuideTheme.configure(store.customAccent, store.customBackground, store.cornerRadius, store.borderWidth, store.guideRowHeight, store.guideRowGap, store.guideTextScale)
        AppFont.select(store.font)
    }
    private fun appearanceChanged() {
        configureAppearance(); themeEditor?.refreshPreview()
        handler.removeCallbacks(updateAppearance); handler.postDelayed(updateAppearance, 80)
    }
    private fun applyTheme() {
        configureAppearance()

        guidePanel.background = GuideTheme.guideBackground(store.guideOpacity, guideSolid)
        // Protect small labels over even a white video frame. Keep the viewer's panel opacity.
        val bar = GuideTheme.panelTint(GuideTheme.current.background, maxLuminance = .025f) or 0xE8000000.toInt()
        timeline.setBackgroundColor(bar); times.setBackgroundColor(bar)
        categoryHeading.setBackgroundColor(bar); remoteHint.setBackgroundColor(bar)
        fun visit(view: View) {
            if (view is Button) { view.background = GuideTheme.background(resources.displayMetrics.density, Color.rgb(30, 30, 30), marker = true); view.setTextColor(GuideTheme.ink()) }
            else if (view is ImageButton) view.background = GuideTheme.background(resources.displayMetrics.density)
            else if (view.tag?.toString()?.startsWith("settings-nav:") == true) { view.background = GuideTheme.background(resources.displayMetrics.density); (view as? TextView)?.setTextColor(GuideTheme.ink()) }
            else if (view is SettingsRow) view.theme()
            if (view is ViewGroup && view !is RecyclerView) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root); sportsPanel.themeSettingsButton(); navigationRail.appearance(); AppFont.apply(root)
        val nostalgia = store.nostalgiaLoading
        val accent = GuideTheme.current.accent
        if (::library.isInitialized) library.panel.appearance(store.guideOpacity, nostalgia)
        playbackLoading.indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
        playbackLoading.useNostalgia(nostalgia, accent)
        loadingBar.useNostalgia(nostalgia, accent)
        sportsPanel.nostalgiaLoading(nostalgia)
        settingsPanel?.background = GuideTheme.settingsBackground(store.guideOpacity)
        if (::scoreStrip.isInitialized) scoreStrip.appearance()
        if (::searchPanel.isInitialized) searchPanel.appearance(store.guideOpacity)
        if (::vodStartPanel.isInitialized) vodStartPanel.appearance()
        if (::details.isInitialized) details.appearance()
        if (::demandControls.isInitialized) demandControls.appearance()
        loadingPanel.background = GuideTheme.glass(resources.displayMetrics.density); retryPanel.background = GuideTheme.glass(resources.displayMetrics.density)
        if (::sportsPanel.isInitialized) sportsPanel.refreshTheme()
        sidebarAdapter.notifyItemRangeChanged(0, sidebarAdapter.itemCount); adapter.refreshTheme()
    }
    private fun subtitleMode(): String = (if (onDemand != null) demandSubtitleMode else owner(current)?.let { selected -> current?.let { channel -> store.channelCaptions(selected, channel) } })
        ?: if (store.captions) CaptionTracks.AUTO else CaptionTracks.OFF
    private fun captionsEnabled() = subtitleMode() != CaptionTracks.OFF
    private fun applyCaptionPreference() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !captionsEnabled())
            .setPreferredTextLanguage(java.util.Locale.getDefault().language)
            .setSelectUndeterminedTextLanguage(true).setSelectTextByDefault(captionsEnabled()).build()
        if (!captionsEnabled()) cancelCaptionProbe()
    }
    private fun selectCaption(choice: CaptionTracks.Choice) {
        if (choice.group.isTrackSelected(choice.index)) return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setOverrideForType(TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index)).build()
    }
    private fun cancelCaptionProbe() { handler.removeCallbacks(probeCaptions); captionProbeScheduled = false }
    private fun reconcileCaptions() {
        if (!started || !captionsEnabled() || player.currentMediaItem?.mediaId != expectedMediaId) { cancelCaptionProbe(); return }
        val choices = CaptionTracks.choices(player.currentTracks)
        val mode = subtitleMode()
        if (mode.startsWith("track:")) choices.firstOrNull { it.key == mode }?.let { cancelCaptionProbe(); selectCaption(it); return }
        // Only rotate guessed compatibility services; never change a provider-declared language.
        if (mode == CaptionTracks.AUTO && !captionSawCue && captionScanCount < 6 && choices.size > 1 && choices.all { it.compatibility }) {
            if (!captionProbeScheduled) { captionProbeScheduled = true; handler.postDelayed(probeCaptions, 8000) }
        } else cancelCaptionProbe()
    }
    private fun setSubtitleMode(mode: String?) {
        val selected = playbackSource() ?: return; val channel = current
        val wasEnabled = captionsEnabled()
        if (onDemand != null) demandSubtitleMode = mode else if (channel != null) store.setChannelCaptions(selected, channel, mode); captionSawCue = false; captionScanCount = 0
        applyCaptionPreference(); reconcileCaptions()
        if (!wasEnabled && captionsEnabled() && playingHls()) { saveDemandProgress(); playAttempt() }
    }
    private fun tracks(type: Int) {
        playbackMenu(); settingsPanel?.selectSetting("Playback")
        renderSettingsPage(if (type == C.TRACK_TYPE_TEXT) "Subtitles" else "Audio track"); settingsPanel?.focusContent()
    }
    @SuppressLint("GestureBackNavigation") // TV-only activity opts out of predictive back in the manifest so hold-Back receives key-down/up.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = routeKey(event) || moveFocus(event)
    /**
     * An arrow key nothing else handled moves the cursor as Android would, but without Android's navigation click, which
     * Library's rows and grids played on every poster: Spare plays its own soft tick instead (see [NavigationSound]).
     * When there is nowhere to go, Android's own handling runs as before.
     */
    private fun moveFocus(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || !event.hasNoModifiers()) return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT; KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP; KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            else -> return false
        }
        val root = window.decorView as? ViewGroup ?: return false
        val focused = root.findFocus() ?: return false
        // The search runs once per press: a scrolling Leanback row answers with the focused view and queues the move for
        // when its scroll ends, so letting Android search again queued a second move and skipped a row.
        val next = focused.focusSearch(direction)
        if (next != null && next !== focused) {
            val area = android.graphics.Rect(); focused.getFocusedRect(area)
            val placed = runCatching { root.offsetDescendantRectToMyCoords(focused, area); root.offsetRectIntoDescendantCoords(next, area) }.isSuccess
            if (if (placed) next.requestFocus(direction, area) else next.requestFocus(direction)) {
                if (store.navigationSound) NavigationSound.play(this, fast = event.repeatCount > 0)
                return true
            }
        }
        // Nowhere to go from here: the focused view's own last chance, as Android gives it.
        root.dispatchUnhandledMove(focused, direction)
        return true
    }
    @SuppressLint("GestureBackNavigation") // See dispatchKeyEvent: remote Back is handled here, with hold detection.
    private fun routeKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            lastInputAt = android.os.SystemClock.elapsedRealtime()
            if (::idleBrowse.isInitialized) idleBrowse.pause()
        }
        // A hold of Left opened the programme list: its repeats and its release must not also move the cursor there.
        if (leftHeld && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) leftHeld = false
            else { if (event.action == KeyEvent.ACTION_UP) leftHeld = false; return true }
        }
        Diagnostics.key(event)
        onboarding?.takeIf { it.opened }?.let { panel ->
            // Loading the new playlist must not pull the remote out of setup: put it back, and let the press carry on from there.
            if (!panel.hasFocus()) { if (event.action == KeyEvent.ACTION_DOWN) panel.refocus(); if (!panel.hasFocus()) return true }
            return super.dispatchKeyEvent(event)
        }
        if (::reminderBanner.isInitialized && reminderBanner.isShown) {
            reminderBanner.focusActions()
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) reminderBackPressed = true
                if (event.action == KeyEvent.ACTION_UP) {
                    if (reminderBackPressed && !event.isCanceled) dismissGameReminder()
                    reminderBackPressed = false
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (::gameWatchPanel.isInitialized && gameWatchPanel.isVisible) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) cancelReminderWatch(); return true }
            return super.dispatchKeyEvent(event)
        }
        if (::vodStartPanel.isInitialized && vodStartPanel.isVisible) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) closeVodStart(); return true }
            return super.dispatchKeyEvent(event)
        }
        if (::searchPanel.isInitialized && searchPanel.isVisible) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) finishSearch(true); return true }
            if (event.keyCode == KeyEvent.KEYCODE_SEARCH) { if (event.action == KeyEvent.ACTION_UP) voiceSearch(); return true }
            return super.dispatchKeyEvent(event)
        }
        // The calendar takes the remote while it has the cursor; in the Sports bar above it, the bar does.
        sportsCalendar?.takeIf { it.opened && it.hasFocus() }?.let { return it.dispatchKeyEvent(event) }
        if (::multiview.isInitialized && multiview.visible) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) { multiview.close(); showGuide(true) }; return true }
            if (event.keyCode == KeyEvent.KEYCODE_MENU) { if (event.action == KeyEvent.ACTION_UP) { multiview.close(); playbackMenu() }; return true }
            return super.dispatchKeyEvent(event)
        }
        settingsPanel?.takeIf { it.opened }?.let { panel ->
            if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) { if (event.keyCode == KeyEvent.KEYCODE_MENU) closeSettings() else panel.back() }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_SEARCH) { if (event.action == KeyEvent.ACTION_UP) { closeSettings(); search() }; return true }
            return super.dispatchKeyEvent(event)
        }
        if (::library.isInitialized && library.opened) {
            if (event.keyCode == KeyEvent.KEYCODE_SEARCH) { if (event.action == KeyEvent.ACTION_UP) search(); return true }
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) libraryBack(); return true }
            if (event.keyCode == KeyEvent.KEYCODE_MENU) { if (event.action == KeyEvent.ACTION_UP) playbackMenu(); return true }
            return super.dispatchKeyEvent(event)
        }
        if ((event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) && scoreStripEntryPressed) {
            if (event.action == KeyEvent.ACTION_UP) scoreStripEntryPressed = false
            return true
        }
        // A games bar on screen never takes a quick Up or Down: they change channel (or game), like a cable box. Holding the
        // arrow toward the bar enters it (see [gamesBarKey]).
        if (::scoreStrip.isInitialized && scoreStrip.isVisible && scoreStrip.interactive) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) scoreStrip.releaseFocus(); return true }
            // The bar is one row: Up and Down never move its cursor (Down used to land on Close). Holding either closes the
            // bar, like Back; the rest of that press is swallowed.
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 1) { scoreStripEntryPressed = true; scoreStrip.releaseFocus() }
                return true
            }
            if (event.keyCode in listOf(KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SEARCH)) { scoreStrip.releaseFocus() }
            else return super.dispatchKeyEvent(event)
        }
        if (guideVisible && pendingFocusList != null && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) return true
        if (guideVisible && !sportsVisible && list.hasFocus()) {
            RemoteKeys.zap(event.keyCode)?.let { step ->
                if (event.action == KeyEvent.ACTION_DOWN && adapter.channels.isNotEmpty()) {
                    val layout = list.layoutManager as LinearLayoutManager
                    val page = (layout.findLastVisibleItemPosition() - layout.findFirstVisibleItemPosition()).coerceAtLeast(1)
                    val at = list.focusedChild?.let(list::getChildAdapterPosition)?.takeIf { it >= 0 } ?: 0
                    // Channel+ moves down the list, matching full screen where +1 is the next channel.
                    focusChannelAt((at + step * page).coerceIn(adapter.channels.indices))
                }
                return true
            }
        }
        if (guideVisible && event.keyCode == KeyEvent.KEYCODE_GUIDE) { if (event.action == KeyEvent.ACTION_UP && current != null && !sportsVisible) showGuide(false); return true }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) { if (event.action == KeyEvent.ACTION_UP) playbackMenu(); return true }
        if (event.keyCode == KeyEvent.KEYCODE_SEARCH) { if (event.action == KeyEvent.ACTION_UP) search(); return true }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) { backLongPressed = false; handler.postDelayed(backHold, ViewConfiguration.getLongPressTimeout().toLong()) }
            if (event.action == KeyEvent.ACTION_UP) { handler.removeCallbacks(backHold); if (!backLongPressed && !event.isCanceled) navigateBack() }
            return true
        }
        // The error on screen always has the remote: an arrow or OK that finds it elsewhere goes to Retry first.
        if (retryPanel.isVisible && !pageInFront() && !multiview.active && !reminderBanner.hasFocus() && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            if (!retryPanel.hasFocus()) { if (event.action == KeyEvent.ACTION_DOWN) focusRetry(); return true }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) return true
        }
        if (onDemand != null && !guideVisible && retryPanel.visibility != View.VISIBLE) {
            if (sleepEnded && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
                if (event.action == KeyEvent.ACTION_UP) resumeAfterSleep(); return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MEDIA_STOP) { if (event.action == KeyEvent.ACTION_UP) stopDemandToLibrary(); return true }
            if (event.keyCode in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                if (event.action == KeyEvent.ACTION_UP) { player.playWhenReady = when (event.keyCode) { KeyEvent.KEYCODE_MEDIA_PLAY -> true; KeyEvent.KEYCODE_MEDIA_PAUSE -> false; else -> !player.playWhenReady }; demandPaused = !player.playWhenReady; showDemandControls() }; return true
            }
            if (event.keyCode in listOf(KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)) { if (event.action == KeyEvent.ACTION_DOWN) seekDemand(if (event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -30000 else 30000); return true }
            if (!demandControls.isShown && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_INFO)) {
                if (event.action == KeyEvent.ACTION_UP) showDemandControls(); return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) handler.removeCallbacks(hideDemandControls)
            return super.dispatchKeyEvent(event)
        }
        if (!guideVisible && retryPanel.visibility != View.VISIBLE) {
            if (details.isVisible) {
                if (event.action == KeyEvent.ACTION_DOWN) { handler.removeCallbacks(hideDetails); handler.postDelayed(hideDetails, 10000) }
                return super.dispatchKeyEvent(event)
            }
            // Left goes to the previous channel; holding it opens this channel's programmes (see [leftHold]).
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) { handler.removeCallbacks(leftHold); handler.postDelayed(leftHold, ViewConfiguration.getLongPressTimeout().toLong()) }
                if (event.action == KeyEvent.ACTION_UP) { handler.removeCallbacks(leftHold); if (!event.isCanceled) recallPrevious() }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_INFO) { if (event.action == KeyEvent.ACTION_UP) showDetails(); return true }
            // A game picked in Sports (issues #12, #15): Up/Down and Channel +/- change game the way they change channel, to
            // the next or previous live game in the games bar's order, without opening the bar. OK opens the games bar.
            val sportsGame = watchingSportsGame()
            // Like a cable box, Up/Down change channel, or game while a game from Sports plays. Holding the arrow that points
            // at the games bar (Down with the bar at the bottom, Up with it at the top) opens the bar, so that arrow acts on
            // release; the other arrow acts on press. OK shows details (a game's streams and scores) as everywhere else.
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                val step = if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                fun change() { if (sportsGame) stepSportsGame(step) else zapBy(step) }
                // While a game plays, either arrow held opens the bar at that edge (Up: top, Down: bottom) and remembers it.
                // With the bar already on screen both arrows wait for release too: a hold on the other arrow used to change
                // channel at once, and again with every key repeat.
                val barShown = ::scoreStrip.isInitialized && scoreStrip.isVisible
                if (sportsGame || barShown || event.keyCode == gamesBarKey()) {
                    fun hold() {
                        if (sportsGame) store.scoreOverlayPosition = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) "Top" else "Bottom"
                        openGamesBar()
                    }
                    // A hold opens the bar; [scoreStripEntryPressed] then swallows the rest of the press, release included.
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 1) { scoreStripEntryPressed = true; hold() }
                    // Some remotes send no repeat for a hold: a press as long as a hold still never changes channel.
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        if (event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()) hold() else change()
                    }
                } else if (event.action == KeyEvent.ACTION_DOWN && (event.repeatCount == 0 || !sportsGame)) change()
                return true
            }
            if (sportsGame) RemoteKeys.zap(event.keyCode)?.let { step -> if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) stepSportsGame(step); return true }
            // Dedicated remote keys: Channel +/-, Page, Last channel, Guide and number entry.
            RemoteKeys.zap(event.keyCode)?.let { step -> if (event.action == KeyEvent.ACTION_DOWN) zapBy(step); return true }
            if (event.keyCode == KeyEvent.KEYCODE_LAST_CHANNEL) { if (event.action == KeyEvent.ACTION_UP) recallPrevious(); return true }
            if (event.keyCode == KeyEvent.KEYCODE_GUIDE) { if (event.action == KeyEvent.ACTION_UP) showGuide(true); return true }
            RemoteKeys.digit(event.keyCode)?.let { digit -> if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) typeChannelDigit(digit); return true }
            if (event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled && !resumeAfterSleep() && event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) showDetails()
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MENU) { if (event.action == KeyEvent.ACTION_UP) playbackMenu(); return true }
        }
        return super.dispatchKeyEvent(event)
    }
    @Deprecated("TV hardware-back fallback")
    @SuppressLint("GestureBackNavigation") // The TV activity opts out of predictive back for remote hold detection.
    override fun onBackPressed() = navigateBack()
    private fun navigateBack() {
        if (::scoreStrip.isInitialized && scoreStrip.isVisible && scoreStrip.interactive) { scoreStrip.releaseFocus(); return }
        if (redZoneAutoPending) { redZoneAutoPending = false; ++sportsMatchEpoch; sportsMatchTask?.cancel(true); sportsPanel.finishTuning(); return }
        if (::vodStartPanel.isInitialized && vodStartPanel.isVisible) { closeVodStart(); return }
        if (::searchPanel.isInitialized && searchPanel.isVisible) { finishSearch(true); if (!library.opened) searchButton.requestFocus(); return }
        if (sportsCalendar?.opened == true) { closeSportsCalendar(); return }
        if (sportsVisible && sportsPanel.watching) { clearSportsPlayback(); sportsMatchTask?.cancel(true); ++sportsMatchEpoch }

        if (::multiview.isInitialized && multiview.active) {
            if (multiview.browsing) { showGuide(false); multiview.present() } else { multiview.close(); showGuide(true) }; return
        }
        if (settingsPanel?.opened == true) { settingsPanel?.back(); return }
        if (library.opened) { libraryBack(); return }
        // With a movie's controls on screen (OK shows them), Back closes them and the movie keeps playing; the next Back
        // leaves the movie for its page in Library.
        if (onDemand != null && demandControls.isShown) { handler.removeCallbacks(hideDemandControls); demandControls.visibility = View.GONE; return }
        if (onDemand != null) { if (startOver != null) goLive() else if (sportsReplayGame != null) returnToSportsReplay() else if (onDemand?.kind == "catchup") returnToLiveChannel() else stopDemandToLibrary(); return }
        if (details.isVisible) closeDetails()
        else if (guideVisible && guideSearch.isVisible) { finishSearch(true); searchButton.requestFocus() }
        else if (retryPanel.isVisible) showGuide(true)
        else if (!guideVisible) {
            // A channel picked in Search returns to the results, unless the remote has since moved to another channel.
            searchReturn?.takeIf { it.channel != null && it.channel == current?.id && onDemand == null && !sportsVisible }?.let { returnToSearch(it); return }
            // Back follows what is on screen: a game returns to the Sports cards (not its stream list);
            // any other channel, such as one recalled with Left, returns to the guide on that channel.
            if (sportsVisible && onDemand == null && !watchingRedZone && playbackGame() == null) {
                stopSportsPrefetch(); sportsVisible = false; focused = current; applyFilter()
            }
            val toCards = sportsVisible && sportsPanel.watching
            showGuide(true); if (toCards) sportsPanel.back()
        }
        else if (list.hasFocus() && guideTimeline.ahead((focused ?: current)?.id)) resetTime()
        // Back from the main menu while in Sports goes to the live TV guide, like choosing Guide.
        else if (sportsVisible && navigationRail.hasFocus()) openSection(false)
        else if (sportsVisible && sportsPanel.back()) return
        else if (list.hasFocus() || (sportsVisible && sportsPanel.hasFocus())) focusSidebar()
        else if (sidebar.hasFocus()) openNavigation()
        else if (!sportsVisible && navigationRail.hasFocus() && current != null) showGuide(false)
        // An empty guide (a search left as a filter that matches nothing) has no row for the remote: clear the search, or go to the categories.
        else if (!sportsVisible && adapter.channels.isEmpty()) { if (query.isNotEmpty()) { clearGuideSearch(); applyFilter(); focusChannel() } else focusSidebar() }
        else focusChannel()
    }
    override fun onStart() { super.onStart(); started = true; Diagnostics.start(); Diagnostics.action("Spare came to the front"); Diagnostics.playback = { if (::player.isInitialized) playbackDiagnostics() else "" }; syncPerformanceOverlay(); if (::searchPanel.isInitialized && searchPanel.isVisible) updatePlaylistSearch(); sportsCalendar?.takeIf { it.opened }?.let { previewCalendarDate(it.activeDate, false); it.refill() }; handler.removeCallbacks(refreshTick); handler.post(refreshTick); deferredRefresh?.let { deferredRefresh = null; mergeRefresh(it) }; scheduleProgrammeIndex(); if (::programmeArtwork.isInitialized) programmeArtwork.resume(); if (::player.isInitialized && (current != null || onDemand != null)) playAttempt(if (hasPlayedChannel) PlaybackPhase.RECONNECTING else PlaybackPhase.OPENING); scheduleEpg(); scheduleSports(); if (!additionalRestoreStarted && additionalRestoreAsked != 0L) handler.post(restoreAdditionalLater); if (onDemand != null) { handler.removeCallbacks(demandTick); handler.postDelayed(demandTick, 1000) } }
    private var pausedPlayback: Boolean? = null
    override fun onResume() {
        super.onResume()
        val resume = pausedPlayback; pausedPlayback = null
        if (resume != null && ::player.isInitialized) {
            if (resume && player.playbackState == Player.STATE_IDLE) playAttempt(PlaybackPhase.RECONNECTING) else player.playWhenReady = resume
            if (resume && !firstFrame && player.playbackState in setOf(Player.STATE_BUFFERING, Player.STATE_READY)) { handler.removeCallbacks(startupTimeout); handler.postDelayed(startupTimeout, startupTimeoutMs()) }
        }
        syncPlaybackMonitoring()
        if (::sportsPanel.isInitialized && guideVisible && sportsVisible) sportsPanel.resumeImages()
        if (::updater.isInitialized) updater.resume()
        onboarding?.resume()
    }
    override fun onPause() {
        if (::voiceInput.isInitialized) voiceInput.stop()
        versionPicker?.dismiss()
        handler.removeCallbacks(confirmPlayback)
        idleBrowse.pause()
        onboarding?.pause()
        if (::updater.isInitialized) updater.pause()
        // Stop audio before any cache, image or lifecycle cleanup. A paused TV app
        // must never continue playing over the launcher or another app.
        if (::player.isInitialized) { pausedPlayback = player.playWhenReady; if (onDemand != null) demandPaused = !player.playWhenReady; player.pause(); saveDemandProgress() }
        cancelPlaybackCallbacks(); stopSportsPrefetch(); clearSportsPlayback(); replayDiscovery?.pause()
        if (::multiview.isInitialized) multiview.close()
        if (::sportsPanel.isInitialized) sportsPanel.pauseImages()
        super.onPause()
    }
    override fun onStop() {
        cancelResultSearch()
        pauseProgrammeIndex()
        cancelSportsExtras()
        stopSportsBackground()
        Diagnostics.action("Spare left the screen"); Diagnostics.stop(); Diagnostics.playback = null
        performanceOverlay?.close()
        performanceOverlay = null
        scoreStripEntryPressed = false; if (::scoreStrip.isInitialized) { cancelScoreTune(); scoreStripOpen = false; scoreStrip.suspend() }; sportsRecovery.pause(); if (vodRequest != null) closeVodStart(restore = false); if (::playlistSearch.isInitialized) playlistSearch.pause(cancel = true); replayDiscovery?.pause(); if (::player.isInitialized) player.stop(); calendarSchedule?.cancel(); calendarSchedule?.stopPrefetch(); flushVideoReadings(); pausedPlayback = null; ++sportsMatchEpoch; sportsMatchTask?.cancel(true); pendingSportsTune = null; if (::gameWatchPanel.isInitialized) gameWatchPanel.dismiss(); dismissGameReminder(); handler.removeCallbacks(refreshTick); if (::programmeArtwork.isInitialized) programmeArtwork.pause(); if (::multiview.isInitialized) multiview.close(); saveDemandProgress(); handler.removeCallbacks(demandTick); handler.removeCallbacks(pollLiveSports); handler.removeCallbacks(retryLiveSports); handler.removeCallbacks(restoreAdditionalLater); handler.removeCallbacks(hideDemandControls); cancelCaptionProbe(); if (::voiceInput.isInitialized) voiceInput.stop(); voiceSearchPending = false; started = false; firstFrame = false; expectedMediaId = ""; closeDetails(); cancelEpgSave(); cacheEpg.run(); handler.removeCallbacks(backHold); handler.removeCallbacks(fetchVisibleEpg); cancelEpgSave(); handler.removeCallbacks(renderSports); sportsRenderPending = false; ++sportsEpoch; sportsComputing = false; sportsDirty = false; sportsTask?.cancel(true); cancelPlaybackCallbacks(); if (::frameRates.isInitialized) frameRates.clear()
        super.onStop()
    }
    @Suppress("DEPRECATION") // The running-low levels are still delivered to apps on screen.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            // The TV is short of memory while Spare is on screen (seen on an onn 4K Pro with several apps open: Android
            // was compressing memory and every app slowed). Free the pictures of screens that are not showing.
            if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
            if (::library.isInitialized && !library.opened) library.panel.trimImages()
            if (::sportsPanel.isInitialized && !(sportsVisible && guideVisible)) sportsPanel.trimImages()
            if (::searchPanel.isInitialized && !searchPanel.isVisible) searchPanel.trimImages()
            if (::details.isInitialized && !details.isVisible) details.trimImages()
            if (::programmeArtwork.isInitialized && !guideVisible) programmeArtwork.trim()
            return
        }
        if (::logos.isInitialized) logos.trim()
        if (::programmeArtwork.isInitialized) programmeArtwork.trim()
        if (::details.isInitialized) details.trimImages()
        if (::scoreStrip.isInitialized) scoreStrip.trimImages()
        if (::sportsPanel.isInitialized) sportsPanel.trimImages()
        if (::library.isInitialized) library.panel.trimImages()
        if (::searchPanel.isInitialized) searchPanel.trimImages()
    }

    override fun onDestroy() {
        handler.removeCallbacks(stopWaitingForHistory); startupRead?.cancel(true)
        if (::scoreStrip.isInitialized) scoreStrip.closeImages()
        if (::playlistSearch.isInitialized) playlistSearch.close()
        if (::searchPanel.isInitialized) searchPanel.closeImages()
        replayDiscovery?.close()
        localTask?.cancel(true)
        calendarSchedule?.close(); sportsCalendar?.closeImages()
        flushVideoReadings()
        PlaylistRefresh.unlisten(this)
        if (::programmeArtwork.isInitialized) programmeArtwork.close()
        if (::multiview.isInitialized) multiview.close()
        details.closeImages()
        library.destroy()
        sportsPanel.closeImages()
        liveSportsTask?.cancel(true)
        if (::voiceInput.isInitialized) voiceInput.stop()
        closed = true
        ++generation
        handler.removeCallbacksAndMessages(null)
        workers.shutdown()
        sportsStreamCache.clear()
        logos.close()
        if (::updater.isInitialized) updater.close()
        if (::player.isInitialized) {
            video.player = null
            player.release()
        }
        super.onDestroy()
    }
    private fun whatsNewReleases() = runCatching { assets.open(WhatsNew.FILE).bufferedReader().use { WhatsNew.parse(it.readText()) } }.getOrDefault(emptyList())
    /**
     * After an update, shows what changed once, a moment after the channel starts. A fresh install goes to first-run
     * setup instead, and a TV with no playlist to play goes to Add playlist; both only remember this version.
     */
    private fun scheduleWhatsNew(existingUser: Boolean, show: Boolean) {
        val current = BuildConfig.VERSION_NAME
        val due = WhatsNew.due(whatsNewReleases(), store.whatsNewSeen, current, existingUser)
        if (due.isEmpty() || !show) { store.whatsNewSeen = current; return }
        handler.postDelayed({ if (!closed && !isFinishing && onboarding == null) {
            store.whatsNewSeen = current
            if (availableUpdate == null) briefNotice("Spare $current updated · What’s new in Settings › Updates")
        } }, 1500)
    }
    private fun notice(title: String, message: String) { if (!isFinishing) AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).create().also(::themed).show() }
    private fun themed(dialog: AlertDialog) { dialog.window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(GuideTheme.glass(resources.displayMetrics.density), dp(24))) }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private var sleepAt = 0L
    private var sleepResume: Channel? = null
    private var sleepEnded = false
    private val sleepTimer = Runnable { endSleepTimer() }
    private fun setSleepTimer(minutes: Int) {
        handler.removeCallbacks(sleepTimer)
        sleepAt = if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0L
        if (minutes > 0) { handler.postDelayed(sleepTimer, minutes * 60_000L); toast("Sleep timer: playback stops in $minutes minutes") }
    }
    /** Stop playback and let the TV's own sleep take over; OK resumes the same channel live. */
    private fun endSleepTimer() {
        sleepAt = 0L; sleepEnded = true
        if (onDemand != null) { saveDemandProgress(); player.playWhenReady = false }
        else { sleepResume = current; player.stop() }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        cornerNotice("Sleep timer ended · press OK to keep watching")
    }
    private fun resumeAfterSleep(): Boolean {
        if (!sleepEnded) return false
        val channel = sleepResume
        clearSleepEnded()
        if (channel != null) tune(channel) else player.playWhenReady = true
        return true
    }
    private fun clearSleepEnded() {
        if (!sleepEnded) return
        sleepEnded = false; sleepResume = null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); digitsOverlay?.visibility = View.GONE
    }
    private fun cornerNotice(text: String) {
        val overlay = digitsOverlay ?: TextView(this).apply {
            tag = "channel-number-entry"; textSize = 20f; typeface = AppFont.face(true); setTextColor(Color.WHITE)
            setPadding(dp(16), dp(10), dp(16), dp(10)); background = GuideTheme.glass(resources.displayMetrics.density)
            root.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(24); marginEnd = dp(24) })
        }.also { digitsOverlay = it }
        overlay.text = text; overlay.visibility = View.VISIBLE; root.bringChildToFront(overlay)
    }
    private val hideNotice = Runnable { digitsOverlay?.visibility = View.GONE }
    /** A short note in the top corner saying what a remote key just did (issue #11). */
    private fun briefNotice(text: String) { cornerNotice(text); handler.removeCallbacks(hideNotice); handler.postDelayed(hideNotice, 2500) }
    /** The next or previous channel in the list being browsed; the channel banner then shows where it landed. */
    private fun zapBy(step: Int) {
        val channels = adapter.channels
        if (channels.isEmpty()) return
        val index = adapter.positionOf(current?.id).coerceAtLeast(0)
        tune(channels[Math.floorMod(index + step, channels.size)])
    }
    /** A game picked in Sports plays full screen on one of its own streams. */
    private fun watchingSportsGame(): Boolean {
        val game = watchingSports ?: return false
        val channel = current ?: return false
        return onDemand == null && !multiview.active && game.channels.any { it.id == channel.id && it.url == channel.url }
    }
    /** The arrow pointing at the games bar: holding it opens the bar (Down for a bar at the bottom, Up at the top). */
    private fun gamesBarKey() = if (store.scoreOverlayPosition == "Top") KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
    private fun gamesBarHint() = "Hold " + if (watchingSportsGame()) "▲▼" else if (store.scoreOverlayPosition == "Top") "▲" else "▼"
    /** Opens the Sports games bar with the cursor on the game playing, wherever the bar sits. */
    private fun openGamesBar() {
        if (!::scoreStrip.isInitialized || current == null) return
        closeDetails(); scoreStripOpen = true; syncScoreStrip()
        if (scoreStrip.isVisible) scoreStrip.enter()
    }
    /** Channel +/- while a game plays: the next or previous live game, in the games bar's order. */
    private fun stepSportsGame(step: Int) {
        val playing = watchingSports?.game ?: return
        val live = SportsScoreStrip.liveGames(liveSports, store.sportsLeagues, store.followedTeams, System.currentTimeMillis()).filter { it.state == "in" }
        // A game found from its channel's listing has its own key: the same two teams are the same game.
        fun same(game: SportsGame) = game.key == playing.key || game.teams.mapTo(hashSetOf()) { it.id } == playing.teams.mapTo(hashSetOf()) { it.id }
        val at = live.indexOfFirst(::same)
        val others = live.filterNot(::same)
        if (others.isEmpty()) { briefNotice("No other live games"); return }
        val next = if (at < 0) others.first() else live[Math.floorMod(at + step, live.size)]
        Diagnostics.action("Sports: ${if (step > 0) "next" else "previous"} game")
        briefNotice((if (step > 0) "Next game" else "Previous game") + "  ·  " + next.title)
        // The switch happens behind the picture, as a channel change does; the games bar stays as it was. Opening the guide
        // or details ends it.
        quickGameStep = next.key.takeIf { !scoreStrip.isVisible }
        selectOverlayGame(next)
    }
    private var channelDigits = ""
    private var digitsOverlay: TextView? = null
    private val commitChannelDigits = Runnable {
        val typed = channelDigits; channelDigits = ""
        val target = RemoteKeys.channelAt(adapter.channels, typed)
        digitsOverlay?.let { overlay -> if (target == null) { overlay.text = "No channel $typed"; handler.postDelayed({ overlay.visibility = View.GONE }, 1200) } else overlay.visibility = View.GONE }
        if (target != null && !guideVisible) tune(target)
    }
    /** Number entry picks the Nth channel of the list being browsed, after a short pause for more digits. */
    private fun typeChannelDigit(digit: Int) {
        handler.removeCallbacks(hideNotice)
        channelDigits = (channelDigits + digit).takeLast(4).trimStart('0')
        if (channelDigits.isEmpty()) return
        val target = RemoteKeys.channelAt(adapter.channels, channelDigits)
        cornerNotice(channelDigits + (target?.let { "  ·  ${it.name}" } ?: ""))
        handler.removeCallbacks(commitChannelDigits); handler.postDelayed(commitChannelDigits, 1500)
    }
}

/** Where screens start beside the resting main menu: its margin, its slim icon column and a gap. */
private const val DOCK_INSET_DP = 84
private const val SUPPORT_LINK = "https://ko-fi.com/mot1us"
private val STREAM_FORMATS = listOf("auto" to "Auto", "ts" to "MPEG-TS", "hls" to "HLS")
private const val SPORTS_QUICK_RETRIES = 4
private const val ADDITIONAL_RESTORE_MAX_WAIT_MS = 45000L
private const val SPORTS_QUICK_RETRY_MS = 3000L
/** A card whose game nothing names yet, while the provider's event channel names are still being read. */
private const val SPORTS_CHECKING_NAMES = SportsPanel.CHECKING_NAMES
/** A card on screen whose search found nothing looks again after this long. */
/** How long Sports' searches wait for the picture behind them. */
private const val PICTURE_ROOM_MS = 10_000L
private const val SPORTS_WARM_RETRY_MS = 30_000L
/** A replay by game times waits this long after the end, so the archive holds the whole game. */
private const val FINISHED_REPLAY_DELAY_MS = 10 * 60000L
/** The provider's event channel names from the last reading, encrypted like the rest of Spare's saved data. */
private const val EVENT_NAMES_FILE = "event-names.enc"
/** Sports cards made ready while Sports is closed: a pause between games, and how often a finished pass checks again. */
private const val SPORTS_BACKGROUND_PAUSE_MS = 1500L
private const val SPORTS_BACKGROUND_IDLE_MS = 30_000L
/** A game nothing named is looked up again in the background after five minutes. */
private const val SPORTS_BACKGROUND_RETRY_MS = 300_000L
private const val SPORTS_BACKGROUND_SCORES_MS = 180_000L
private const val SPORTS_BACKGROUND_QUIET_MS = 1_800_000L
private const val SPORTS_BACKGROUND_SOON_MS = 1_800_000L
private const val SPORTS_BACKGROUND_STARTING_MS = 600_000L
private const val SPORTS_BACKGROUND_STARTING_SCORES_MS = 60_000L
/** A live game off screen looks again less often; its card keeps the last result meanwhile. */
private const val SPORTS_WARM_LATER_RETRY_MS = 180_000L
/** The pause between lookups for games off screen. */
private const val SPORTS_WARM_LATER_PAUSE_MS = 1000L
/** How long one reading of the guide for other live sports is used before it is read again. */
private const val SPORTS_COVERAGE_MS = 60000L
