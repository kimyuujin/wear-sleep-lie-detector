package com.worker.sleeplie.reward

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.worker.sleeplie.MainActivity
import com.worker.sleeplie.R
import com.worker.sleeplie.ui.StatusText

/**
 * Reward notifications on two dedicated channels, so the vibration pattern can be changed
 * in the system notification settings (Android fixes a channel's pattern at creation; later
 * changes belong to the user).
 *
 * - [BEDTIME_CHANNEL_ID] "취침 누움 달성 보상": soft short-short-long rhythm, no sound.
 * - [MORNING_CHANNEL_ID] "기상 아침 보상": brighter triple tap, no sound.
 *
 * Importance DEFAULT is the lowest level that vibrates; HIGH would pop up and light the
 * screen of a sleeper. Every notify() is guarded by the POST_NOTIFICATIONS check and a
 * SecurityException catch.
 */
object RewardAlerts {
    private const val TAG = "RewardAlerts"

    const val BEDTIME_CHANNEL_ID = "sleep_reward_bedtime"
    const val MORNING_CHANNEL_ID = "sleep_reward_morning"

    /** Short-short-long, gentle enough not to wake but distinct from a single notification buzz. */
    val BEDTIME_PATTERN = longArrayOf(0, 80, 120, 80, 180, 220)
    val MORNING_PATTERN = longArrayOf(0, 60, 90, 60, 90, 60, 160, 260)

    // 42/43 are the monitor service's ongoing and end notifications. Test / preview posts
    // get their own ids so they never replace an unread real reward.
    private const val BEDTIME_NOTIFICATION_ID = 44
    private const val MORNING_NOTIFICATION_ID = 45
    private const val BEDTIME_TEST_NOTIFICATION_ID = 46
    private const val MORNING_PREVIEW_NOTIFICATION_ID = 47

    private const val REQ_OPEN_BEDTIME = 10
    private const val REQ_OPEN_MORNING = 11
    private const val REQ_OPEN_PREVIEW = 12

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        // createNotificationChannel only updates name/description of an existing channel,
        // never the vibration the user may have changed.
        nm.createNotificationChannel(
            NotificationChannel(BEDTIME_CHANNEL_ID, "취침 누움 달성 보상", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "밤에 10분 누움을 달성했을 때 울리는 보상 진동"
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = BEDTIME_PATTERN
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(MORNING_CHANNEL_ID, "기상 아침 보상", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "전날 밤 달성 후 아침에 보내는 축하 알림"
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = MORNING_PATTERN
                setShowBadge(false)
            }
        )
    }

    fun canPost(context: Context): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return granted && nm.areNotificationsEnabled()
    }

    private fun feedbackFor(context: Context, channelId: String): RewardFeedback {
        val nm = context.getSystemService(NotificationManager::class.java)
        val channel = nm?.getNotificationChannel(channelId)
        val importance = channel?.importance ?: NotificationManager.IMPORTANCE_DEFAULT
        val canPost = nm != null && canPost(context)
        val channelBlocked = importance == NotificationManager.IMPORTANCE_NONE
        val channelVibrates = RewardFeedbackPolicy.channelVibrates(channel?.shouldVibrate() ?: true, importance)
        val dndActive = nm != null &&
            RewardFeedbackPolicy.dndActive(nm.currentInterruptionFilter, channel?.canBypassDnd() ?: false)
        return if (channelId == MORNING_CHANNEL_ID) {
            RewardFeedbackPolicy.decideMorning(canPost, channelBlocked, channelVibrates, dndActive)
        } else {
            RewardFeedbackPolicy.decide(canPost, channelBlocked, channelVibrates, dndActive)
        }
    }

    /** What a real morning post would do right now; [RewardFeedback.NONE] means it cannot post. */
    fun morningFeedback(context: Context): RewardFeedback {
        val app = context.applicationContext
        ensureChannels(app)
        return feedbackFor(app, MORNING_CHANNEL_ID)
    }

    /** Removes the real morning notification (the app already celebrated that night). */
    fun cancelMorning(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(MORNING_NOTIFICATION_ID)
    }

    /** Bedtime reward: replaces the hard-coded double pulse with the user-editable channel. */
    fun bedtimeReward(context: Context, testMode: Boolean, amountKrw: Int, totalKrw: Int) {
        val app = context.applicationContext
        ensureChannels(app)
        val text = if (testMode) StatusText.TEST_SUCCESS else "+${StatusText.won(amountKrw)} 적립 (누적 ${StatusText.won(totalKrw)})"
        deliver(app, BEDTIME_CHANNEL_ID) {
            post(
                app, if (testMode) BEDTIME_TEST_NOTIFICATION_ID else BEDTIME_NOTIFICATION_ID,
                NotificationCompat.Builder(app, BEDTIME_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_moon)
                    .setContentTitle("일찍 눕기 달성")
                    .setContentText(text)
                    .setContentIntent(openApp(app, REQ_OPEN_BEDTIME, Intent(app, MainActivity::class.java)))
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .build(),
            )
        }
    }

    /**
     * Morning celebration notification. A tap opens the app with [nightKey] (or the preview
     * flag), which replays the confetti once. Never vibrates directly (see
     * [RewardFeedbackPolicy.decideMorning]). Returns false when nothing was posted.
     */
    fun morningReward(context: Context, nightKey: String?, amountKrw: Int, totalKrw: Int, preview: Boolean): Boolean {
        val app = context.applicationContext
        ensureChannels(app)
        val tap = Intent(app, MainActivity::class.java).apply {
            if (preview) putExtra(MainActivity.EXTRA_MORNING_PREVIEW, true)
            else putExtra(MainActivity.EXTRA_MORNING_NIGHT_KEY, nightKey)
        }
        val text = MorningRewardLogic.notificationText(amountKrw, totalKrw)
        return deliver(app, MORNING_CHANNEL_ID) {
            post(
                app, if (preview) MORNING_PREVIEW_NOTIFICATION_ID else MORNING_NOTIFICATION_ID,
                NotificationCompat.Builder(app, MORNING_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_moon)
                    .setContentTitle(if (preview) "좋은 아침! (미리보기)" else "좋은 아침!")
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(openApp(app, if (preview) REQ_OPEN_PREVIEW else REQ_OPEN_MORNING, tap))
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_EVENT)
                    .build(),
            )
        }
    }

    /**
     * Returns true when the notification was posted. A failed bedtime post falls back to a
     * direct haptic; the morning never buzzes without a notification (it may wake a sleeper).
     */
    private inline fun deliver(context: Context, channelId: String, postIt: () -> Boolean): Boolean {
        val hapticFallback = channelId != MORNING_CHANNEL_ID
        return when (feedbackFor(context, channelId)) {
            RewardFeedback.NOTIFY -> postIt().also { if (!it && hapticFallback) Haptics.softDouble(context) }
            RewardFeedback.NOTIFY_AND_HAPTIC -> postIt().also { Haptics.softDouble(context) }
            RewardFeedback.HAPTIC_ONLY -> {
                Haptics.softDouble(context)
                false
            }
            RewardFeedback.NONE -> false
        }
    }

    /** False when the system refused the post (permission revoked between check and call). */
    private fun post(context: Context, id: Int, notification: Notification): Boolean {
        if (!canPost(context)) return false
        return try {
            context.getSystemService(NotificationManager::class.java).notify(id, notification)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "notify refused", e)
            false
        }
    }

    private fun openApp(context: Context, requestCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /**
     * Opens the bedtime reward channel settings. Wear OS builds without the channel screen
     * fall back to the app notification settings, then to the app details page.
     * Returns false when none of them could be opened.
     */
    // NEW_TASK is added only for a non-Activity context, where startActivity requires it.
    @SuppressLint("WearRecents")
    fun openBedtimeChannelSettings(context: Context): Boolean {
        ensureChannels(context)
        val pkg = context.packageName
        val candidates = listOf(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
                .putExtra(Settings.EXTRA_CHANNEL_ID, BEDTIME_CHANNEL_ID),
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)),
        )
        for (intent in candidates) {
            // Outside an Activity (e.g. an application context) a new task is mandatory.
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (e: ActivityNotFoundException) {
                Log.i(TAG, "settings screen missing: ${intent.action}")
            } catch (e: RuntimeException) {
                // SecurityException, AndroidRuntimeException (no NEW_TASK), vendor quirks.
                Log.i(TAG, "settings screen refused: ${intent.action}", e)
            }
        }
        return false
    }
}
