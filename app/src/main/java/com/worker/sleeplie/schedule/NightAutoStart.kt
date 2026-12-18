package com.worker.sleeplie.schedule

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.worker.sleeplie.MainActivity
import com.worker.sleeplie.R
import com.worker.sleeplie.data.AppSettings
import com.worker.sleeplie.data.MonitorRepository
import com.worker.sleeplie.data.RewardStore
import com.worker.sleeplie.reward.Haptics
import com.worker.sleeplie.reward.RewardAlerts
import com.worker.sleeplie.service.LieDownMonitorService
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Android glue for the 23:00 automatic monitor start. Decisions come from
 * [NightAutoStartLogic]; this object only schedules the alarm, re-arms it when it rings,
 * and falls back to a one-tap notification plus soft vibration when a background foreground
 * service start is not allowed (Android 12+ exact alarm / start restriction).
 */
object NightAutoStart {
    private const val TAG = "NightAutoStart"
    const val ACTION_AUTO_START = "com.worker.sleeplie.action.NIGHT_AUTO_START"
    const val REQ_ALARM = 30
    const val REQ_SHOW_ALARM = 31
    const val REQ_FALLBACK_OPEN = 32
    const val FALLBACK_NOTIFICATION_ID = 48
    const val CHANNEL_ID = "evening_transition"

    private val STATUS_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    fun sync(context: Context) {
        val app = context.applicationContext
        val settings = AppSettings(app).load()
        val ledger = RewardStore(app).load()
        val at = NightAutoStartLogic.nextTriggerAt(
            enabled = settings.autoStartEnabled,
            minuteOfDay = settings.autoStartMinuteOfDay,
            now = LocalDateTime.now(),
            lastRewardNightKey = ledger.lastRewardNightKey,
        )
        val am = app.getSystemService(AlarmManager::class.java)
        val pi = alarmIntent(app)
        if (at == null) {
            am?.cancel(pi)
            MonitorRepository.setAutoStartStatus("자동 시작 꺼짐")
            return
        }
        if (am == null) {
            MonitorRepository.setAutoStartStatus("자동 시작 예약 실패")
            return
        }
        val triggerMs = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            val show = PendingIntent.getActivity(
                app, REQ_SHOW_ALARM,
                Intent(app, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            // setAlarmClock gives a background FGS start exemption on Android 12+ when exact
            // alarms are allowed. Otherwise fall back to an inexact Doze-safe alarm.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                try {
                    am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, show), pi)
                } catch (e: SecurityException) {
                    Log.w(TAG, "exact alarm denied, falling back", e)
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
                }
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            }
            MonitorRepository.setAutoStartStatus("자동 시작 예약 ${at.format(STATUS_TIME)}")
        } catch (t: Throwable) {
            Log.w(TAG, "auto start schedule failed", t)
            MonitorRepository.setAutoStartStatus("자동 시작 예약 실패")
        }
    }

    /** Alarm rang: re-arm the next night first, then start monitoring or fall back to a tap. */
    fun onAlarm(context: Context) {
        val app = context.applicationContext
        sync(app)
        val settings = AppSettings(app).load()
        val ledger = RewardStore(app).load()
        val now = LocalDateTime.now()
        val shouldStart = NightAutoStartLogic.shouldStartOnAlarm(
            enabled = settings.autoStartEnabled,
            minuteOfDay = settings.autoStartMinuteOfDay,
            now = now,
            lastRewardNightKey = ledger.lastRewardNightKey,
            alreadyRunning = MonitorRepository.state.value.running,
        )
        if (!shouldStart) return
        try {
            LieDownMonitorService.start(app, ready = false, autoStarted = true)
        } catch (e: SecurityException) {
            Log.w(TAG, "auto start denied", e)
            fallbackStart(app)
        } catch (e: RuntimeException) {
            // Includes ForegroundServiceStartNotAllowedException on Android 12+.
            Log.w(TAG, "auto start not allowed", e)
            fallbackStart(app)
        }
    }

    private fun fallbackStart(app: Context) {
        ensureFallbackChannel(app)
        Haptics.softSingle(app)
        if (!RewardAlerts.canPost(app)) return
        val open = PendingIntent.getActivity(
            app, REQ_FALLBACK_OPEN,
            Intent(app, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_AUTO_START, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_moon)
            .setContentTitle("23:00 취침 전환 시작")
            .setContentText("탭해서 누움 감지를 시작하세요")
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            app.getSystemService(NotificationManager::class.java).notify(FALLBACK_NOTIFICATION_ID, notification)
        } catch (t: Throwable) {
            Log.w(TAG, "fallback notification failed", t)
        }
    }

    private fun ensureFallbackChannel(app: Context) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "저녁 전환 시작", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "23:00 자동 시작이 막혔을 때 한 번에 시작하는 알림"
                setShowBadge(false)
            }
        )
    }

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQ_ALARM,
            Intent(context, NightAutoStartAlarmReceiver::class.java).setAction(ACTION_AUTO_START),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/** Explicit, non-exported target of the nightly auto-start alarm. */
class NightAutoStartAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == NightAutoStart.ACTION_AUTO_START) NightAutoStart.onAlarm(context)
    }
}
