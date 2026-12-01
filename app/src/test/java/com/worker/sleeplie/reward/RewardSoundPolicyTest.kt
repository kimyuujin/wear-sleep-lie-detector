package com.worker.sleeplie.reward

import com.worker.sleeplie.data.SettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RewardSoundPolicyTest {

    // AudioManager ringer modes and NotificationManager interruption filters.
    private val silent = 0
    private val vibrate = 1
    private val normal = 2
    private val filterAll = 1
    private val filterPriority = 2
    private val filterNone = 3

    private val quiet = SoundEnvironment(ringerMode = normal, interruptionFilter = filterAll, canBypassDnd = false, monitoring = false)

    private fun play(sound: RewardSound, morning: Boolean = true, bedtime: Boolean = true, env: SoundEnvironment = quiet) =
        RewardSoundPolicy.shouldPlay(sound, morning, bedtime, env)

    @Test
    fun `defaults are morning on and bedtime off`() {
        val s = SettingsState()
        assertTrue(s.morningSoundEnabled)
        assertFalse(s.bedtimeSoundEnabled)
        assertTrue(play(RewardSound.MORNING, s.morningSoundEnabled, s.bedtimeSoundEnabled))
        assertFalse(play(RewardSound.BEDTIME, s.morningSoundEnabled, s.bedtimeSoundEnabled))
    }

    @Test
    fun `each sound follows only its own toggle`() {
        assertTrue(play(RewardSound.MORNING, morning = true, bedtime = false))
        assertFalse(play(RewardSound.MORNING, morning = false, bedtime = true))
        assertTrue(play(RewardSound.BEDTIME, morning = false, bedtime = true))
        assertFalse(play(RewardSound.BEDTIME, morning = true, bedtime = false))
    }

    @Test
    fun `vibrate or silent ringer mutes both sounds`() {
        for (sound in RewardSound.values()) {
            assertTrue(play(sound, env = quiet.copy(ringerMode = normal)))
            assertFalse(play(sound, env = quiet.copy(ringerMode = vibrate)))
            assertFalse(play(sound, env = quiet.copy(ringerMode = silent)))
        }
    }

    @Test
    fun `do not disturb mutes unless the channel is an exception`() {
        for (sound in RewardSound.values()) {
            assertFalse(play(sound, env = quiet.copy(interruptionFilter = filterPriority)))
            assertFalse(play(sound, env = quiet.copy(interruptionFilter = filterNone)))
            assertTrue("priority exception", play(sound, env = quiet.copy(interruptionFilter = filterPriority, canBypassDnd = true)))
            // INTERRUPTION_FILTER_UNKNOWN (0) is not treated as DND, as in RewardFeedbackPolicy.
            assertTrue(play(sound, env = quiet.copy(interruptionFilter = 0)))
        }
    }

    @Test
    fun `a running lie-down session mutes sounds, like the disabled preview chip`() {
        for (sound in RewardSound.values()) {
            assertFalse(play(sound, env = quiet.copy(monitoring = true)))
        }
    }

    @Test
    fun `every gate must pass`() {
        val allOpen = quiet.copy(interruptionFilter = filterPriority, canBypassDnd = true)
        assertTrue(play(RewardSound.BEDTIME, env = allOpen))
        assertFalse(play(RewardSound.BEDTIME, bedtime = false, env = allOpen))
        assertFalse(play(RewardSound.BEDTIME, env = allOpen.copy(ringerMode = vibrate)))
        assertFalse(play(RewardSound.BEDTIME, env = allOpen.copy(monitoring = true)))
    }

    @Test
    fun `morning is brighter and bedtime is soft`() {
        assertEquals(0.85f, RewardSoundPolicy.volume(RewardSound.MORNING), 0.0001f)
        assertEquals(0.40f, RewardSoundPolicy.volume(RewardSound.BEDTIME), 0.0001f)
    }
}
