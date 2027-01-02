package eu.wohlben.qits.landing

import android.media.AudioManager
import android.view.WindowManager
import eu.wohlben.qits.landing.voice.VoiceAgentRef
import eu.wohlben.qits.landing.voice.VoiceLiveState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MainActivityWindowPolicyTest {

    @Test
    fun `sets FLAG_KEEP_SCREEN_ON and voice volume stream only while voiceState is active`() {
        var volumeStream = AudioManager.USE_DEFAULT_STREAM_TYPE
        var flags = 0
        val agent = VoiceAgentRef("a1", "Refiner")

        fun applyState(state: VoiceLiveState) {
            VoiceActivityWindowPolicy.apply(
                active = state.isActive,
                setVolumeControlStream = { volumeStream = it },
                addWindowFlags = { flags = flags or it },
                clearWindowFlags = { flags = flags and it.inv() },
            )
        }

        // Idle -> screen awake flag stays clear.
        applyState(VoiceLiveState.Idle)
        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, volumeStream)
        assertFalse((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)

        // Connecting -> active, sets FLAG_KEEP_SCREEN_ON and routes volume keys to call stream.
        applyState(VoiceLiveState.Connecting(agent))
        assertEquals(AudioManager.STREAM_VOICE_CALL, volumeStream)
        assertTrue((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)

        // Live -> stays active with FLAG_KEEP_SCREEN_ON set.
        applyState(VoiceLiveState.Live(agent, muted = true))
        assertEquals(AudioManager.STREAM_VOICE_CALL, volumeStream)
        assertTrue((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)

        // Idle after call ends -> clears FLAG_KEEP_SCREEN_ON and restores default volume stream.
        applyState(VoiceLiveState.Idle)
        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, volumeStream)
        assertFalse((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)

        // Live -> Error clears FLAG_KEEP_SCREEN_ON.
        applyState(VoiceLiveState.Live(agent))
        assertTrue((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
        applyState(VoiceLiveState.Error(agent, "Connection lost"))
        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, volumeStream)
        assertFalse((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
    }

    @Test
    fun `clear on dispose clears FLAG_KEEP_SCREEN_ON without disturbing unrelated window flags`() {
        var volumeStream = AudioManager.STREAM_VOICE_CALL
        val unrelatedFlag = WindowManager.LayoutParams.FLAG_SECURE
        var flags = unrelatedFlag or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON

        VoiceActivityWindowPolicy.clear(
            setVolumeControlStream = { volumeStream = it },
            clearWindowFlags = { flags = flags and it.inv() },
        )

        assertEquals(AudioManager.USE_DEFAULT_STREAM_TYPE, volumeStream)
        assertFalse((flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
        assertTrue((flags and unrelatedFlag) != 0)
    }
}
