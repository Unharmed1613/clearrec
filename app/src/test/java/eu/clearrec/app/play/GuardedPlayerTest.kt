package eu.clearrec.app.play

import androidx.media3.common.C
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class GuardedPlayerTest {
    private var state = Player.STATE_READY
    private var position = 1_000L
    private var duration = 60_000L
    private var blocked = false
    private val calls = mutableListOf<String>()
    private val inner = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, method, args ->
        when (method.name) {
            "getPlaybackState" -> state
            "getCurrentPosition" -> position
            "getDuration" -> duration
            else -> {
                calls += method.name + args.orEmpty().joinToString(prefix = "(", postfix = ")")
                null
            }
        }
    } as Player
    private val player = GuardedPlayer(inner) { blocked }

    @Test
    fun nothingPlaysDuringARecording() {
        blocked = true
        for (each in listOf(Player.STATE_READY, Player.STATE_ENDED, Player.STATE_IDLE)) {
            state = each
            player.play()
            player.playWhenReady = true
        }
        assertEquals(emptyList<String>(), calls)
        player.playWhenReady = false
        assertEquals(listOf("setPlayWhenReady(false)"), calls)
    }

    @Test
    fun afterTheEndItStartsAnew() {
        state = Player.STATE_ENDED
        player.play()
        assertEquals(listOf("seekTo(0)", "setPlayWhenReady(true)"), calls)
    }

    @Test
    fun atTheVeryEndItStartsAnew() {
        position = 59_999
        player.play()
        assertEquals(listOf("seekTo(0)", "setPlayWhenReady(true)"), calls)
    }

    @Test
    fun withoutADurationThePositionStays() {
        duration = C.TIME_UNSET
        player.play()
        assertEquals(listOf("setPlayWhenReady(true)"), calls)
    }

    @Test
    fun aStoppedPlayerIsPreparedAgain() {
        state = Player.STATE_IDLE
        player.playWhenReady = true
        assertEquals(listOf("prepare()", "setPlayWhenReady(true)"), calls)
    }

    @Test
    fun otherwiseItJustPlays() {
        player.play()
        assertEquals(listOf("setPlayWhenReady(true)"), calls)
    }
}
