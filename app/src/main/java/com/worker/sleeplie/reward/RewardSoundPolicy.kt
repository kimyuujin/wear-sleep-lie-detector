package com.worker.sleeplie.reward

/** Which reward sound effect to play. */
enum class RewardSound {
    /** Morning confetti replay (app open, notification tap, preview). */
    MORNING,

    /** 10-minute lie-down achieved at night (test mode included). */
    BEDTIME,
}

/** Device state read at the moment of playing, kept as plain values for the pure policy. */
data class SoundEnvironment(
    /** AudioManager.getRingerMode(): 0 silent, 1 vibrate, 2 normal. */
    val ringerMode: Int,
    /** NotificationManager.getCurrentInterruptionFilter() (0 unknown, 1 all, 2+ DND). */
    val interruptionFilter: Int,
    /** The matching reward channel may bypass Do Not Disturb (user-granted priority exception). */
    val canBypassDnd: Boolean,
    /** A lie-down session is running: sound and the speaker's buzz would move the motion sensor. */
    val monitoring: Boolean,
)

/**
 * Pure decision for the optional reward sound effects (no Android). Every gate must pass:
 * the per-sound toggle, a normal ringer, no Do Not Disturb unless the channel is an
 * exception, and no running lie-down session (same rule as the disabled preview chip).
 */
object RewardSoundPolicy {
    // AudioManager.RINGER_MODE_NORMAL, kept here so the policy stays testable without Android.
    const val RINGER_MODE_NORMAL = 2

    /** Playback volume (MediaPlayer left/right gain). The bedtime cue stays low and soft. */
    const val MORNING_VOLUME = 0.85f
    const val BEDTIME_VOLUME = 0.40f

    fun enabled(sound: RewardSound, morningSoundEnabled: Boolean, bedtimeSoundEnabled: Boolean): Boolean =
        when (sound) {
            RewardSound.MORNING -> morningSoundEnabled
            RewardSound.BEDTIME -> bedtimeSoundEnabled
        }

    fun shouldPlay(
        sound: RewardSound,
        morningSoundEnabled: Boolean,
        bedtimeSoundEnabled: Boolean,
        env: SoundEnvironment,
    ): Boolean = when {
        !enabled(sound, morningSoundEnabled, bedtimeSoundEnabled) -> false
        env.ringerMode != RINGER_MODE_NORMAL -> false
        RewardFeedbackPolicy.dndActive(env.interruptionFilter, env.canBypassDnd) -> false
        env.monitoring -> false
        else -> true
    }

    fun volume(sound: RewardSound): Float = when (sound) {
        RewardSound.MORNING -> MORNING_VOLUME
        RewardSound.BEDTIME -> BEDTIME_VOLUME
    }
}
