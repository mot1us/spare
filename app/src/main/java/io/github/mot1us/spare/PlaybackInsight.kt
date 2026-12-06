package io.github.mot1us.spare

import androidx.media3.common.PlaybackException

/** Only diagnose what the player observed. A transfer stall cannot identify the faulty network hop. */
internal object PlaybackInsight {
    const val RANGE = "The source sent the wrong part of the video. Try another copy."
    const val TIMEOUT = "The connection timed out while waiting for data."
    const val DECODER = "The TV couldn’t decode this video. Try a different format."
    const val NO_DATA = "No video data is arriving. Check the connection or try another source."
    const val SLOW = "Video is arriving slower than it plays. Try a smaller copy."
    const val RENDER = "Video is buffered but frames are dropping. The TV may be struggling to display it."
    const val WAITING = "Waiting for more video. There isn’t enough information to tell why yet."
    fun failure(code: Int, http: Int?, range: Boolean, timeout: Boolean): String? = when {
        range -> RANGE
        code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> DECODER
        code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED || code == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ->
            "The TV couldn’t start audio output. Try a different audio track."
        http != null -> "The source returned HTTP $http." + when (http) {
            401, 403 -> " Access was refused."
            404, 410 -> " The requested video or segment wasn’t found."
            429 -> " The source is limiting requests."
            else -> ""
        }
        timeout || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> TIMEOUT
        code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "Spare couldn’t connect to the video source."
        else -> null
    }
    fun stall(bufferMs: Long, ageMs: Long, idleMs: Long, receivedMbps: Double, neededMbps: Double, dropped: Int): String = when {
        bufferMs >= 3000 && dropped >= 5 -> RENDER
        bufferMs >= 3000 -> "Video is buffered. Waiting for playback to advance."
        ageMs >= 5000 && idleMs >= 5000 -> NO_DATA
        ageMs >= 10000 && neededMbps > 0 && receivedMbps > 0 && receivedMbps < neededMbps * .85 -> SLOW
        else -> WAITING
    }
}
