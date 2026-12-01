@file:androidx.annotation.OptIn(UnstableApi::class)

package io.github.rymos.turbotube.twitch

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import io.github.rymos.turbotube.core.twitch.PlaylistCleaner
import io.github.rymos.turbotube.core.twitch.TwitchApi
import io.github.rymos.turbotube.core.twitch.TwitchStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plays one live channel. Ads are kept out in two steps: [TwitchApi.stream] picks a way into the
 * stream that carries the full picture ([AdFilterDataSource] cuts out what still gets through), and
 * during a break the playlist is watched from the outside so the player is moved on as soon as the
 * break is over — instead of waiting in a black picture.
 */
class TwitchPlayer(
    context: Context,
    private val api: TwitchApi,
    private val scope: CoroutineScope,
    private val login: String,
    private val onState: (State) -> Unit,
) {
    sealed interface State {
        data object Loading : State
        data object Playing : State
        data object AdBreak : State
        data class Failed(val message: String) : State
    }

    private val main = Handler(Looper.getMainLooper())
    private val cleaner = PlaylistCleaner()
    private val http = DefaultHttpDataSource.Factory()
        .setUserAgent(TwitchApi.USER_AGENT)
        .setAllowCrossProtocolRedirects(true)
    private var stream: TwitchStream? = null
    private var adBreak = false
    private var errorsInRow = 0
    private var loadJob: Job? = null
    private var backJob: Job? = null

    /** Looks at the stream playlist while a break runs. */
    private var probeJob: Job? = null

    private val dataSources = AdFilterDataSource.Factory(http, cleaner) { inBreak ->
        main.post { onAdBreak(inBreak) }
    }

    val exoPlayer: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        playWhenReady = true
        addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    errorsInRow = 0
                    if (!adBreak) onState(State.Playing)
                }
            }

            override fun onPlayerError(error: PlaybackException) = recover(error)

            // Which way into the stream is playing, and in which resolution. A low picture can
            // be a poor quality ladder or a track selection that never climbs; the log tells
            // the two apart without guessing.
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                Log.i(TAG, "Bild: ${videoSize.width}x${videoSize.height}")
            }

            override fun onTracksChanged(tracks: Tracks) {
                for (group in tracks.groups) {
                    if (group.type != C.TRACK_TYPE_VIDEO) continue
                    for (i in 0 until group.length) {
                        if (!group.isTrackSelected(i)) continue
                        Log.i(TAG, "Spur: ${format(group.getTrackFormat(i))}")
                    }
                }
            }
        })
    }

    fun start() = load(skip = null)

    /** Back to the live edge, for example after the app was in the background. */
    fun resume() {
        exoPlayer.seekToDefaultPosition()
        exoPlayer.prepare()
        exoPlayer.play()
    }

    fun pause() = exoPlayer.pause()

    /** Caps the picture at this many lines (1080, 720 …); null lets the player choose. */
    fun setMaxHeight(height: Int?) {
        Log.i(TAG, "Grenze: ${height?.let { "${it}p" } ?: "keine"}")

        val params = exoPlayer.trackSelectionParameters.buildUpon()
        if (height == null) params.clearVideoSizeConstraints() else params.setMaxVideoSize(Int.MAX_VALUE, height)
        exoPlayer.trackSelectionParameters = params.build()
    }

    fun release() {
        loadJob?.cancel()
        backJob?.cancel()
        probeJob?.cancel()
        main.removeCallbacksAndMessages(null)
        exoPlayer.release()
    }

    private fun load(skip: String?, adFreeOnly: Boolean = false, lowNoAds: Boolean = false) {
        loadJob?.cancel()
        if (stream == null) onState(State.Loading)
        loadJob = scope.launch {
            val found = runCatching {
                api.stream(login, skip, adFreeOnly, lowNoAds) { Log.i(TAG, "Zugang-Prüfung $it") }
            }.getOrElse {
                if (stream == null) onState(State.Failed(it.message ?: "Der Stream lässt sich nicht laden."))
                return@launch
            }
            play(found)
        }
    }

    private fun play(found: TwitchStream) {
        stream = found
        Log.i(TAG, "Zugang: ${found.playerType}")
        val source = HlsMediaSource.Factory(dataSources)
            .setAllowChunklessPreparation(true)
            .createMediaSource(MediaItem.fromUri(found.url))
        exoPlayer.setMediaSource(source)
        // Straight to the live edge: after a break the old position is minutes behind, and the
        // player would sit in the buffer instead of showing the stream.
        exoPlayer.seekToDefaultPosition()
        exoPlayer.prepare()
        exoPlayer.play()
        watchForBetterStream()
    }

    private fun onAdBreak(inBreak: Boolean) {
        if (inBreak == adBreak) return
        adBreak = inBreak
        if (inBreak) {
            // Every way into the stream carries the same break, so switching helps nothing. Watch
            // the playlist from the outside and move the player on the moment the break is over;
            // until then the last picture stands still, the screen does not go black.
            Log.i(TAG, "Werbepause beginnt")
            onState(if (exoPlayer.playbackState == Player.STATE_READY) State.Playing else State.AdBreak)
            watchBreak()
        } else {
            probeJob?.cancel()
            onState(if (exoPlayer.playbackState == Player.STATE_READY) State.Playing else State.Loading)
        }
    }

    /**
     * Reads the stream playlist every couple of seconds while a break runs. As soon as it is clean
     * again the player jumps to the live edge: what it still holds is minutes behind, and waiting
     * for the player's own next playlist request would leave the picture frozen.
     */
    private fun watchBreak() {
        probeJob?.cancel()
        val url = stream?.url ?: return
        probeJob = scope.launch {
            while (true) {
                delay(BREAK_POLL_MS)
                val clean = runCatching { !api.hasAds(url) }.getOrDefault(false)
                Log.i(TAG, "Werbepause: Prüfung → ${if (clean) "vorbei" else "läuft noch"}")
                if (!clean) continue
                main.post {
                    if (!adBreak) return@post
                    adBreak = false
                    Log.i(TAG, "Werbepause vorbei, springe ans Live-Ende")
                    exoPlayer.seekToDefaultPosition()
                    exoPlayer.prepare()
                    exoPlayer.play()
                    onState(State.Playing)
                }
                return@launch
            }
        }
    }

    /**
     * "autoplay" is the last resort: no ads, but only 360p. While it plays, look now and then
     * for a fuller picture — ads or not, a cut-out ad break at 1080p beats 360p.
     */
    private fun watchForBetterStream() {
        backJob?.cancel()
        val current = stream ?: return
        if (current.playerType == TwitchApi.PLAYER_TYPES.first()) return
        backJob = scope.launch {
            while (true) {
                delay(BETTER_STREAM_CHECK_MS)
                if (adBreak) continue
                val better = runCatching { api.stream(login) }.getOrNull() ?: continue
                if (better.playerType != current.playerType &&
                    TwitchApi.PLAYER_TYPES.indexOf(better.playerType) < TwitchApi.PLAYER_TYPES.indexOf(current.playerType)
                ) {
                    Log.i(TAG, "Zurück auf vollen Bild: ${better.playerType}")
                    play(better)
                    return@launch
                }
            }
        }
    }

    /**
     * Live streams break off now and then; while ads are cut out the playlist also stands still,
     * which the player reports as an error. Start again at the live edge; after a few failures
     * in a row fetch a fresh stream address, and only give up after that fails too.
     */
    private fun recover(error: PlaybackException) {
        errorsInRow++
        if (errorsInRow > MAX_ERRORS) {
            onState(State.Failed("Der Stream bricht immer wieder ab (${error.errorCodeName})."))
            return
        }
        main.postDelayed({
            if (errorsInRow % REFRESH_EVERY == 0) {
                load(skip = null)
            } else {
                exoPlayer.seekToDefaultPosition()
                exoPlayer.prepare()
            }
        }, RETRY_DELAY_MS)
    }

    private companion object {
        const val TAG = "Turbotube"
        const val MAX_ERRORS = 30
        const val REFRESH_EVERY = 4
        const val RETRY_DELAY_MS = 1_000L
        const val BETTER_STREAM_CHECK_MS = 60_000L

        /** How often a running ad break is looked at, so the picture comes back right after it. */
        const val BREAK_POLL_MS = 1_000L

        /** A video format in one line, for the log. */
        fun format(format: Format): String =
            "${format.width}x${format.height} " +
                "${format.frameRate?.toInt() ?: "?"}fps " +
                "${format.bitrate?.div(1000) ?: "?"}kbit/s codec=${format.codecs ?: "?"}"
    }
}
