package eu.clearrec.app.play

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/** So close to the end there is nothing left to hear. Seeking to the end stops just before it. */
private const val END_MS = 50

/**
 * What everyone controls: the app, the notification, headset keys. Refuses to play while
 * [isBlocked], and otherwise makes sure that play does play, whatever happened before.
 */
@OptIn(UnstableApi::class)
internal class GuardedPlayer(player: Player, private val isBlocked: () -> Boolean) : ForwardingPlayer(player) {
    override fun play() = playWhenReady(true)

    override fun setPlayWhenReady(playWhenReady: Boolean) = playWhenReady(playWhenReady)

    private fun playWhenReady(play: Boolean) {
        if (play) {
            if (isBlocked()) return
            // Someone may have paused or moved to the very end, which does not count as ended.
            val atEnd = duration != C.TIME_UNSET && duration > 0 && currentPosition >= duration - END_MS
            if (playbackState == Player.STATE_ENDED || atEnd) seekTo(0)
            if (playbackState == Player.STATE_IDLE) prepare()
        }
        super.setPlayWhenReady(play)
    }
}
