package com.worker.sleeplie.reward

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log
import com.worker.sleeplie.R
import com.worker.sleeplie.data.AppSettings
import com.worker.sleeplie.data.MonitorRepository

/**
 * One-shot reward sound effects on the notification stream. The decision lives in
 * [RewardSoundPolicy]; this object only reads the device state, plays the raw resource once
 * and releases the [MediaPlayer] on completion, on error and on any failure. Nothing here may
 * crash the caller: every failure is logged and swallowed.
 */
object RewardSoundPlayer {
    private const val TAG = "RewardSoundPlayer"

    /** Strong references keep a playing instance from being garbage-collected mid-sound. */
    private val active = mutableSetOf<MediaPlayer>()

    private val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * Plays [sound] once when the latest saved toggle and the device state allow it.
     * Returns true when playback started.
     */
    fun playIfAllowed(context: Context, sound: RewardSound): Boolean {
        val app = context.applicationContext
        return try {
            // Re-read the saved settings: a running session holds a snapshot from its start.
            val settings = AppSettings(app).load()
            val env = environment(app, sound)
            if (!RewardSoundPolicy.shouldPlay(sound, settings.morningSoundEnabled, settings.bedtimeSoundEnabled, env)) {
                false
            } else {
                start(app, sound)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "reward sound skipped: $sound", t)
            false
        }
    }

    private fun environment(context: Context, sound: RewardSound): SoundEnvironment {
        val am = context.getSystemService(AudioManager::class.java)
        val nm = context.getSystemService(NotificationManager::class.java)
        val channelId = when (sound) {
            RewardSound.MORNING -> RewardAlerts.MORNING_CHANNEL_ID
            RewardSound.BEDTIME -> RewardAlerts.BEDTIME_CHANNEL_ID
        }
        return SoundEnvironment(
            // Unknown audio service: treat as silent rather than risk a loud surprise.
            ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_SILENT,
            interruptionFilter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            canBypassDnd = nm?.getNotificationChannel(channelId)?.canBypassDnd() ?: false,
            monitoring = MonitorRepository.state.value.running,
        )
    }

    private fun resourceOf(sound: RewardSound): Int = when (sound) {
        RewardSound.MORNING -> R.raw.morning_reward_confetti
        RewardSound.BEDTIME -> R.raw.bedtime_relief_plagal
    }

    private fun start(context: Context, sound: RewardSound): Boolean {
        val player = MediaPlayer()
        return try {
            player.setAudioAttributes(ATTRIBUTES)
            context.resources.openRawResourceFd(resourceOf(sound)).use { afd ->
                player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            val volume = RewardSoundPolicy.volume(sound)
            player.setVolume(volume, volume)
            player.setOnCompletionListener { release(it) }
            player.setOnErrorListener { mp, what, extra ->
                Log.w(TAG, "playback error $what/$extra: $sound")
                release(mp)
                true
            }
            // A few-KB local resource: a synchronous prepare is short and keeps the flow simple.
            player.prepare()
            synchronized(active) { active.add(player) }
            player.start()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "reward sound failed: $sound", t)
            release(player)
            false
        }
    }

    private fun release(player: MediaPlayer) {
        synchronized(active) { active.remove(player) }
        try {
            player.release()
        } catch (t: Throwable) {
            Log.w(TAG, "release failed", t)
        }
    }
}
