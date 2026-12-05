package io.github.mot1us.spare

import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection

/**
 * One allocator/player, with a steadier startup cushion for on-demand files. Movies and episodes may buffer more than live
 * channels ([vodBytes]): a 4K remux fills the live budget with a few seconds of video, so a connection slightly slower
 * than the film stalled every 15 to 20 seconds.
 */
@UnstableApi
class PlaybackLoadControl(private val targetBytes: Int = bufferBytes(), private val vodBytes: Int = vodBufferBytes(), private val base: LoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMs(60000, 90000, 1500, 10000)
    .setTargetBufferBytes(targetBytes).setPrioritizeTimeOverSizeThresholds(false).build()) : LoadControl {
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    // Explicitly forward Media3's default interface methods as well as abstract ones.
    override fun onPrepared(playerId: PlayerId) = base.onPrepared(playerId)
    override fun onTracksSelected(parameters: LoadControl.Parameters, groups: TrackGroupArray, selections: Array<out ExoTrackSelection?>) = base.onTracksSelected(parameters, groups, selections)
    override fun onStopped(playerId: PlayerId) = base.onStopped(playerId)
    override fun onReleased(playerId: PlayerId) = base.onReleased(playerId)
    override fun getAllocator(playerId: PlayerId) = base.getAllocator(playerId)
    override fun getBackBufferDurationUs(playerId: PlayerId) = base.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: PlayerId) = base.retainBackBufferFromKeyframe(playerId)
    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!onDemand(parameters)) return base.shouldContinueLoading(parameters)
        // Up to the movie budget, and at most two minutes ahead.
        return base.getAllocator(parameters.playerId).totalBytesAllocated < vodBytes && parameters.bufferedDurationUs < VOD_AHEAD_US
    }
    private fun onDemand(parameters: LoadControl.Parameters): Boolean {
        val timeline = parameters.timeline
        val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        return index >= 0 && timeline.getWindow(timeline.getPeriod(index, period).windowIndex, window).mediaItem.localConfiguration?.tag == VOD
    }
    override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaPeriodId, bufferedDurationUs: Long) = base.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (!onDemand(parameters)) return base.shouldStartPlayback(parameters)
        // ExoPlayer handles fully loaded short files/the end of a file separately.
        // High-bitrate files may reach the byte budget before the time cushion.
        // Resume with those queued bytes rather than waiting for data we cannot allocate. After a stall, gather more before
        // resuming: a film arriving slightly slower than it plays then pauses now and then instead of every few seconds.
        // The first start waits for Media3's usual 2.5 s, as other players do: a 4K title then opens about a second sooner.
        val cushionUs = if (parameters.rebuffering) VOD_REBUFFER_US else VOD_START_US
        return Util.getPlayoutDurationForMediaDuration(parameters.bufferedDurationUs, parameters.playbackSpeed) >= cushionUs ||
            parameters.bufferedDurationUs > 0 && base.getAllocator(parameters.playerId).totalBytesAllocated >= vodBytes
    }

    companion object {
        const val VOD = "spare-vod"
        const val VOD_START_US = 2_500_000L
        const val VOD_AHEAD_US = 120_000_000L
        const val VOD_REBUFFER_US = 20_000_000L
        /** Movies and episodes: about two fifths of the heap, at most 160 MB (with Spare's large heap on an onn, 384 MB). */
        fun vodBufferBytes(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int {
            val mib = 1024 * 1024
            return (maxHeapBytes * 2 / 5).coerceIn(32L * mib, 160L * mib).toInt()
        }
        /** A byte target, not a whole-app memory limit; leave room for guide/decoders. */
        fun bufferBytes(maxHeapBytes: Long = Runtime.getRuntime().maxMemory(), multiview: Boolean = false): Int {
            val mib = 1024 * 1024
            return (maxHeapBytes / if (multiview) 16 else 4).coerceIn(
                (if (multiview) 8L else 32L) * mib, (if (multiview) 24L else 96L) * mib).toInt()
        }
    }
}
