package com.worker.sleeplie.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.worker.sleeplie.MainActivity
import com.worker.sleeplie.R
import com.worker.sleeplie.data.AppSettings
import com.worker.sleeplie.data.MonitorRepository
import com.worker.sleeplie.data.ProcessScope
import com.worker.sleeplie.data.RewardCommit
import com.worker.sleeplie.data.RewardStore
import com.worker.sleeplie.data.SensorDebug
import com.worker.sleeplie.data.SettingsState
import com.worker.sleeplie.data.WearMode
import com.worker.sleeplie.detector.DetectorConfig
import com.worker.sleeplie.detector.GravityTracker
import com.worker.sleeplie.detector.LieDownDetector
import com.worker.sleeplie.detector.LieDownStateMachine
import com.worker.sleeplie.detector.MotionWindow
import com.worker.sleeplie.detector.NightKey
import com.worker.sleeplie.detector.Phase
import com.worker.sleeplie.detector.PostureClass
import com.worker.sleeplie.detector.RewardEvent
import com.worker.sleeplie.nudge.EveningNudgeConfig
import com.worker.sleeplie.nudge.EveningNudgeStateMachine
import com.worker.sleeplie.nudge.NudgeDismissReason
import com.worker.sleeplie.nudge.NudgePhase
import com.worker.sleeplie.nudge.NudgeUpdate
import com.worker.sleeplie.reward.Haptics
import com.worker.sleeplie.reward.RewardNotifier
import com.worker.sleeplie.ui.StatusText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * Foreground service that reads gravity, accelerometer and off-body sensors at a low rate,
 * feeds the pure [LieDownStateMachine], and triggers the reward once.
 *
 * Threading: sensor callbacks, the watchdog tick and all session state run on [sensorHandler].
 * Intents arrive on the main thread. [sessionGen], [finishing] and [sessionActive] change
 * together under [stateLock]: a new session bumps the generation, and exactly one ending
 * (reward, user stop, timeout, error) wins [claimFinish] for a generation. Every deferred
 * step carries its generation and does nothing once a newer session has started.
 *
 * Session bounds: see [SessionBudget]. The partial wake lock always has a 15 minute timeout
 * and is refreshed only while a session runs.
 */
class LieDownMonitorService : Service(), SensorEventListener {

    private lateinit var sensorManager: SensorManager
    private lateinit var sensorThread: HandlerThread
    private lateinit var sensorHandler: Handler
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockAcquiredAt = 0L

    private val stateLock = Any()

    /** 0 until the first ACTION_START: such a service has no session and nothing pending. */
    @Volatile private var sessionGen = 0

    @Volatile private var sessionActive = false

    /** True from the moment an ending was decided until the next session is created. */
    @Volatile private var finishing = true

    /** Newest start id seen (main thread); the final stop uses it so no intent is orphaned. */
    @Volatile private var latestStartId = 0

    /** True while the evening transition nudge is ACTIVE: blocks the stop button. */
    @Volatile private var nudgeActive = false

    // Session state (sensorHandler thread only).
    private var machine: LieDownStateMachine? = null
    private var detector: LieDownDetector? = null
    private var nudgeMachine: EveningNudgeStateMachine? = null
    private var motionWindow: MotionWindow? = null
    private var gravityTracker = GravityTracker()
    private var budget: SessionBudget? = null
    private var settings: SettingsState = SettingsState()
    private var rewardedNightKey: String? = null
    private var hasGravitySensor = false
    private var wearMode = WearMode.SENSOR
    private var wornFromSensor: Boolean? = null
    private var pendingStepDelta = 0L
    private var lastNudgeEvalMs = 0L
    private var lastNudgePosture: PostureClass? = null
    private var lastNudgeMotion: Float? = null
    private var sessionStartMs = 0L
    private var lastTickMs = 0L
    private var lastEvalMs = 0L
    private var lastPublishMs = 0L
    private var lastPublishedPhase: Phase? = null
    private var lastPublishedSecond = -1

    // Ongoing notification (sensor thread after the first post).
    @Volatile private var lastNotificationText: String? = null
    private var pendingNotificationText: String? = null
    private var lastNotifyMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sensorThread = HandlerThread("lie-sensor").also { it.start() }
        sensorHandler = Handler(sensorThread.looper)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_STOP -> handleStop(startId)
            ACTION_CONFIRM_READY -> handleConfirmReady(startId)
            ACTION_START -> handleStart(
                startId,
                intent.getBooleanExtra(EXTRA_READY, false),
                intent.getBooleanExtra(EXTRA_AUTO_START, false),
            )
            ACTION_NFC_TAG -> handleNfcTag(startId, intent.getStringExtra(EXTRA_NFC_TAG_ID) ?: "")
            ACTION_TRIGGER_TEST_NUDGE -> handleTriggerTestNudge(startId)
            // Restarted without an intent (or unknown action) and no session: do not resume silently.
            else -> if (sessionGen == 0) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private fun handleStart(startId: Int, ready: Boolean, autoStarted: Boolean = false) {
        if (!startForegroundSafely(startId)) return
        val newGen = synchronized(stateLock) {
            if (sessionActive && !finishing) {
                null
            } else {
                finishing = false
                sessionActive = false
                ++sessionGen
            }
        }
        if (newGen != null) {
            sensorHandler.post { startSession(newGen, ready, autoStarted) }
        } else if (ready) {
            val gen = sessionGen
            sensorHandler.post { confirmReady(gen) }
        }
    }

    private fun handleStop(startId: Int) {
        if (nudgeActive) {
            // The button alone cannot dismiss an active evening transition nudge.
            MonitorRepository.setMessage("버튼 해제 불가: 30초 보행·NFC·15초 눕기로 해제")
            return
        }
        if (sessionGen == 0) {
            // Fresh service created just for this intent: nothing to stop.
            stopSelfResult(startId)
            return
        }
        // Claimed on the main thread right away, so a reward or timeout racing with this tap
        // cannot run, and a stop arriving after the reward cannot overwrite ACHIEVED.
        val gen = sessionGen
        if (claimFinish(gen)) sensorHandler.post { teardown(gen, "중지됨", timedOut = false) }
        // Otherwise an ending (e.g. the reward sync) is already in flight; its endService stops us.
    }

    private fun handleNfcTag(startId: Int, tagId: String) {
        if (sessionGen == 0) {
            stopSelfResult(startId)
            return
        }
        if (finishing) return
        val gen = sessionGen
        sensorHandler.post { onNfcTag(gen, tagId) }
    }

    private fun handleTriggerTestNudge(startId: Int) {
        if (sessionActive && !finishing && sessionGen != 0) {
            val gen = sessionGen
            sensorHandler.post { triggerTestNudgeNow(gen) }
            return
        }
        if (!startForegroundSafely(startId)) return
        val newGen = synchronized(stateLock) {
            if (sessionActive && !finishing) {
                null
            } else {
                finishing = false
                sessionActive = false
                ++sessionGen
            }
        }
        if (newGen != null) {
            sensorHandler.post {
                startSession(newGen, ready = false, autoStarted = false)
                if (newGen == sessionGen && sessionActive && !finishing) triggerTestNudgeNow(newGen)
            }
        }
    }

    private fun handleConfirmReady(startId: Int) {
        when {
            // Fresh service created just for this intent: nothing to confirm.
            sessionGen == 0 -> stopSelfResult(startId)
            // An ending is in flight; its endService stops the service with the newest start id.
            finishing -> Unit
            else -> {
                val gen = sessionGen
                sensorHandler.post { confirmReady(gen) }
            }
        }
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            sessionGen++
            finishing = true
            sessionActive = false
        }
        nudgeActive = false
        sensorHandler.removeCallbacksAndMessages(null)
        sensorManager.unregisterListener(this)
        releaseWakeLock()
        sensorThread.quitSafely()
        serviceScope.cancel()
        MonitorRepository.update { it.copy(running = false, nudge = null) }
        super.onDestroy()
    }

    /** Atomically marks the ending of [gen]. False when another ending or a newer session won. */
    private fun claimFinish(gen: Int): Boolean = synchronized(stateLock) {
        if (gen != sessionGen || finishing) {
            false
        } else {
            finishing = true
            true
        }
    }

    // ---- session -------------------------------------------------------------------------

    private fun startSession(gen: Int, ready: Boolean, autoStarted: Boolean = false) {
        if (gen != sessionGen || finishing) return
        // A previous session may still hold registrations: start clean.
        sensorManager.unregisterListener(this)
        sensorHandler.removeCallbacksAndMessages(TICK_TOKEN)
        settings = AppSettings(this).load()
        val ledger = RewardStore(this).load()
        rewardedNightKey = ledger.lastRewardNightKey
        MonitorRepository.publishLedger(ledger)
        MonitorRepository.update { it.copy(rewardCommit = null, message = null, morningBanner = null, nudge = null) }
        RewardNotifier.retryPendingAsync(this)

        if (!settings.testMode && ledger.lastRewardNightKey == NightKey.of(LocalDateTime.now())) {
            // Already rewarded tonight: stop before touching sensors or the wake lock.
            if (claimFinish(gen)) {
                MonitorRepository.update { it.copy(running = false, message = "오늘은 이미 적립함") }
                serviceScope.launch { endService(gen) }
            }
            return
        }

        val config = DetectorConfig.forSettings(
            testMode = settings.testMode,
            requireReadyCheck = settings.requireReadyCheck,
            ignoreActiveWindow = settings.ignoreActiveWindow,
        )
        machine = LieDownStateMachine(config, ledger.lastRewardNightKey).also { it.arm(ready) }
        detector = LieDownDetector(config)
        val nudgeConfig = EveningNudgeConfig.forSettings(
            enabled = settings.eveningNudgeEnabled,
            registeredNfcTagIds = settings.registeredNfcTagIds,
            testMode = settings.testMode,
        )
        nudgeMachine = EveningNudgeStateMachine(nudgeConfig, ledger.lastRewardNightKey)
        nudgeActive = false
        motionWindow = MotionWindow(config.motionWindowMillis, config.minMotionSamples)
        gravityTracker = GravityTracker(STALL_MS, LPF)
        val activeLimitMs = when {
            settings.testMode -> TEST_SESSION_MS
            autoStarted || settings.eveningNudgeEnabled -> EVENING_SESSION_MS
            else -> ACTIVE_SESSION_MS
        }
        budget = SessionBudget(
            activeLimitMs = activeLimitMs,
            hardCapMs = HARD_CAP_MS,
        )
        wornFromSensor = null
        pendingStepDelta = 0L
        lastNudgeEvalMs = 0L
        lastNudgePosture = null
        lastNudgeMotion = null
        val now = SystemClock.elapsedRealtime()
        sessionStartMs = now
        lastTickMs = now
        lastEvalMs = now
        lastPublishedPhase = null
        lastPublishedSecond = -1

        val sensorError = registerSensors()
        if (sensorError != null) {
            finishSession(gen, sensorError, timedOut = false)
            return
        }
        // A stop may have been claimed while registering: do not publish a running state.
        if (gen != sessionGen || finishing) return
        acquireWakeLock()
        sessionActive = true
        MonitorRepository.update { it.copy(running = true, message = wearWarning()) }
        evaluate(gen, now)
        scheduleTick(gen)
    }

    /**
     * Registers sensors. Returns an error message when the session cannot run. An unusable
     * wear check (permission denied or registration failed) is known at once, so the session
     * ends with an explanation instead of idling until the time limit.
     */
    private fun registerSensors(): String? {
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return "가속도 센서 없음: 감지 불가"
        if (!register(accel)) return "가속도 센서 등록 실패: 감지 불가"

        // No gravity sensor or failed registration: low-pass filter the accelerometer instead.
        val grav = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        hasGravitySensor = grav != null && register(grav)

        val bodySensorsGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) ==
            PackageManager.PERMISSION_GRANTED
        // Without the permission a missing sensor may just be hidden: never assume worn.
        if (!bodySensorsGranted) return "신체 센서 권한 필요: 착용 확인 불가로 감지 종료"
        val offBody = sensorManager.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        wearMode = when {
            offBody == null -> WearMode.NO_SENSOR_FALLBACK
            register(offBody) -> WearMode.SENSOR
            else -> return "착용 센서 등록 실패: 감지 종료"
        }
        registerStepDetectorIfAllowed()
        return null
    }

    /** Hardware steps are an optional accelerator; no sensor or no permission still uses accel. */
    @SuppressLint("MissingPermission")
    private fun registerStepDetectorIfAllowed() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val step = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) ?: return
        try {
            if (!register(step)) Log.w(TAG, "step detector registration failed")
        } catch (t: Throwable) {
            Log.w(TAG, "step detector skipped", t)
        }
    }

    private fun register(sensor: Sensor): Boolean =
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL, sensorHandler)

    private fun wearWarning(): String? = when (wearMode) {
        WearMode.BLOCKED -> "착용 확인 불가: 적립 보류"
        WearMode.NO_SENSOR_FALLBACK -> "착용 센서 없음: 착용으로 간주"
        WearMode.SENSOR -> null
    }

    private fun currentWorn(): Boolean? = when (wearMode) {
        WearMode.SENSOR -> wornFromSensor
        WearMode.NO_SENSOR_FALLBACK -> true
        WearMode.BLOCKED -> null
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (finishing || !sessionActive) return
        val gen = sessionGen
        val now = SystemClock.elapsedRealtime()
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                motionWindow?.add(now, x, y, z)
                gravityTracker.onAccelerometer(now, x, y, z)
                // Gravity sensor missing or silent: the low-pass accelerometer drives evaluation.
                if (!gravityTracker.gravitySensorFresh(now)) evaluate(gen, now)
            }
            Sensor.TYPE_GRAVITY -> {
                gravityTracker.onGravity(now, event.values[0], event.values[1], event.values[2])
                evaluate(gen, now)
            }
            Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> {
                wornFromSensor = event.values[0] != 0f
                evaluate(gen, now)
            }
            Sensor.TYPE_STEP_DETECTOR -> {
                val steps = event.values.firstOrNull()?.toLong() ?: 0L
                pendingStepDelta += steps.coerceAtLeast(1L)
                evaluate(gen, now)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun confirmReady(gen: Int) {
        if (gen != sessionGen || finishing) return
        machine?.confirmReady() ?: return
        // Reflect the tap at once instead of waiting for the next sensor event.
        evaluate(gen, SystemClock.elapsedRealtime())
    }

    private fun evaluate(gen: Int, now: Long) {
        if (gen != sessionGen || finishing) return
        val m = machine ?: return
        val d = detector ?: return
        val g = gravityTracker.current(now)
        val axis = g?.let(d::axisGravity)
        val motion = motionWindow?.level(now)
        val worn = currentWorn()
        val posture = d.classify(worn, axis, motion)
        val wall = LocalDateTime.now()
        val update = m.evaluate(now, wall, posture)
        lastEvalMs = now

        val reward = update.reward
        if (reward != null) {
            onReward(gen, reward)
        } else {
            evaluateNudge(gen, now, wall, posture, motion)
            publish(now, g, motion, worn, force = false)
        }
    }

    private fun evaluateNudge(
        gen: Int,
        now: Long,
        wall: LocalDateTime,
        posture: PostureClass,
        motion: Float?,
        stepDeltaOverride: Long? = null,
    ) {
        if (gen != sessionGen || finishing) return
        val nm = nudgeMachine ?: return
        val steps = stepDeltaOverride ?: pendingStepDelta.also { pendingStepDelta = 0L }
        val nightKey = NightKey.of(wall)
        val achieved = !settings.testMode && rewardedNightKey == nightKey
        val update = nm.evaluate(
            nowMs = now,
            wallTime = wall,
            posture = posture,
            motionLevel = motion,
            stepDelta = steps,
            achievedTonight = achieved,
        )
        lastNudgeEvalMs = now
        lastNudgePosture = posture
        lastNudgeMotion = motion
        applyNudgeUpdate(now, nm, update)
    }

    private fun applyNudgeUpdate(now: Long, nm: EveningNudgeStateMachine, update: NudgeUpdate) {
        nudgeActive = update.snapshot.phase == NudgePhase.ACTIVE
        val waveform = update.emitWaveform
        if (waveform != null) {
            Haptics.playWaveform(this, waveform.timings, waveform.amplitudes, alarmUsage = true)
            nm.onHapticFired(now, waveform.durationMs)
        }
        update.dismissedReason?.let { reason ->
            when (reason) {
                NudgeDismissReason.WALKING_30S -> {
                    Haptics.confirmDismiss(this)
                    MonitorRepository.setMessage("보행 30초 확인: 전환 해제")
                }
                NudgeDismissReason.LYING_DOWN -> {
                    Haptics.confirmDismiss(this)
                    MonitorRepository.setMessage("수평 누움 확인: 전환 해제")
                }
                NudgeDismissReason.NFC_TAG -> {
                    Haptics.confirmDismiss(this)
                    MonitorRepository.setMessage("NFC 태그 확인: 전환 해제")
                }
                NudgeDismissReason.ACHIEVED_TONIGHT ->
                    MonitorRepository.setMessage("오늘 밤 달성: 전환 해제")
                NudgeDismissReason.MAX_DURATION_TIMEOUT ->
                    MonitorRepository.setMessage("전환 검증 시간 초과: 해제")
            }
        }
        val snap = nm.snapshot()
        MonitorRepository.update { it.copy(nudge = snap) }
        machine?.snapshot()?.let { pendingNotificationText = StatusText.notificationLine(it, snap) }
        flushNotification(now)
    }

    private fun onNfcTag(gen: Int, tagId: String) {
        if (gen != sessionGen || finishing) return
        val nm = nudgeMachine ?: return
        val now = SystemClock.elapsedRealtime()
        val update = nm.onNfcTag(now, tagId)
        applyNudgeUpdate(now, nm, update)
    }

    private fun triggerTestNudgeNow(gen: Int) {
        if (gen != sessionGen || finishing) return
        val nm = nudgeMachine ?: return
        val now = SystemClock.elapsedRealtime()
        val update = nm.triggerManualTest(now, LocalDateTime.now())
        applyNudgeUpdate(now, nm, update)
    }

    // ---- watchdog ------------------------------------------------------------------------

    private fun scheduleTick(gen: Int) {
        sensorHandler.postDelayed({ tick(gen) }, TICK_TOKEN, TICK_MS)
    }

    /** Runs every second even when sensor callbacks stall: timeouts, wake lock, UI. */
    private fun tick(gen: Int) {
        if (gen != sessionGen || finishing || !sessionActive) return
        val now = SystemClock.elapsedRealtime()
        val lastSample = gravityTracker.lastSampleMs ?: sessionStartMs
        val stalled = now - lastSample >= STALL_MS
        if (stalled) {
            // Both motion sensors silent: anchor the interruption at the last real sample so the
            // 60 s reset is not pushed back by watchdog evaluations at "now".
            onSilence(gen, now, lastSample)
        } else if (now - lastEvalMs >= STALL_MS) {
            evaluate(gen, now)
        }
        if (finishing) return
        if (lastNudgeEvalMs != now) {
            val posture = if (stalled) PostureClass.NO_DATA else lastNudgePosture ?: PostureClass.NO_DATA
            val motion = if (stalled) null else lastNudgeMotion
            evaluateNudge(gen, now, LocalDateTime.now(), posture, motion)
            if (finishing) return
        }

        val m = machine ?: return
        val phase = m.phase
        val streak = phase == Phase.COUNTING || phase == Phase.PAUSED
        val inWindow = m.config.effectiveIgnoreWindow || m.config.activeWindow.contains(LocalTime.now())
        val end = budget?.tick(now - lastTickMs, now - sessionStartMs, inWindow, streak)
        lastTickMs = now
        refreshWakeLock(now)
        flushNotification(now)

        when (end) {
            SessionEnd.ACTIVE_LIMIT, SessionEnd.HARD_CAP ->
                finishSession(gen, "시간 초과로 감지 종료", timedOut = true)
            SessionEnd.WINDOW_CLOSED ->
                finishSession(gen, "활성 시간이 끝나 감지 종료", timedOut = true)
            null -> scheduleTick(gen)
        }
    }

    private fun onSilence(gen: Int, now: Long, lastSampleMs: Long) {
        if (gen != sessionGen || finishing) return
        val m = machine ?: return
        val wall = LocalDateTime.now()
        m.onSensorSilence(now, wall, lastSampleMs)
        lastEvalMs = now
        evaluateNudge(gen, now, wall, PostureClass.NO_DATA, null)
        publish(now, null, null, currentWorn(), force = false)
    }

    // ---- ending --------------------------------------------------------------------------

    private fun onReward(gen: Int, event: RewardEvent) {
        if (!claimFinish(gen)) return
        nudgeActive = false
        sessionActive = false
        sensorManager.unregisterListener(this)
        sensorHandler.removeCallbacksAndMessages(TICK_TOKEN)
        // Hide the stop chip right away; the ACHIEVED snapshot stays until the next session.
        MonitorRepository.update {
            it.copy(
                running = false,
                snapshot = machine?.snapshot(),
                rewardCommit = RewardCommit.PENDING,
                nudge = null,
            )
        }
        // Ledger commit and sync run in the process scope, so they survive the service stop.
        val notifier = RewardNotifier(this, RewardStore(this), ProcessScope)
        val currentSettings = settings
        val achieved = ProcessScope.async { notifier.onAchieved(event, currentSettings) }
        serviceScope.launch {
            withTimeoutOrNull(SYNC_WAIT_MS) {
                val syncJob = try {
                    achieved.await()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "reward handling failed", t)
                    MonitorRepository.update { it.copy(rewardCommit = RewardCommit.FAILED, message = "적립 처리 오류: 보상 보류") }
                    null
                }
                syncJob?.join()
            }
            endService(gen)
        }
    }

    private fun finishSession(gen: Int, reason: String, timedOut: Boolean) {
        if (!claimFinish(gen)) return
        teardown(gen, reason, timedOut)
    }

    /** Sensor thread, after this generation's ending was claimed. */
    private fun teardown(gen: Int, reason: String, timedOut: Boolean) {
        if (gen != sessionGen) return
        nudgeActive = false
        sessionActive = false
        sensorManager.unregisterListener(this)
        sensorHandler.removeCallbacksAndMessages(TICK_TOKEN)
        machine?.disarm()
        MonitorRepository.update {
            it.copy(running = false, snapshot = machine?.snapshot(), message = reason, nudge = null)
        }
        if (timedOut) {
            Haptics.softSingle(this)
            postEndNotification(reason)
        }
        serviceScope.launch { endService(gen) }
    }

    /** Main thread. Ignored when a newer session has started meanwhile. */
    private fun endService(gen: Int) {
        if (gen != sessionGen) return
        releaseWakeLock()
        MonitorRepository.update { it.copy(running = false) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Main thread like onStartCommand, so latestStartId is the newest delivered intent.
        stopSelfResult(latestStartId)
    }

    // ---- UI state ------------------------------------------------------------------------

    private fun publish(now: Long, g: FloatArray?, motion: Float?, worn: Boolean?, force: Boolean) {
        val snap = machine?.snapshot() ?: return
        val phaseChanged = snap.phase != lastPublishedPhase
        val secondChanged = snap.elapsedSeconds != lastPublishedSecond
        if (!force && !phaseChanged && !secondChanged && now - lastPublishMs < PUBLISH_INTERVAL_MS) return
        lastPublishMs = now
        lastPublishedSecond = snap.elapsedSeconds
        lastPublishedPhase = snap.phase
        val nudgeSnap = nudgeMachine?.snapshot()
        MonitorRepository.update {
            it.copy(
                running = true,
                snapshot = snap,
                debug = SensorDebug(
                    g?.get(0), g?.get(1), g?.get(2), motion, worn, wearMode,
                    hasGravitySensor = hasGravitySensor && gravityTracker.gravitySensorFresh(now),
                ),
                nudge = nudgeSnap,
            )
        }
        pendingNotificationText = StatusText.notificationLine(snap, nudgeSnap)
        flushNotification(now)
    }

    // ---- wake lock -----------------------------------------------------------------------

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SleepLie:monitor")
            .also { it.setReferenceCounted(false); wakeLock = it }
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        wakeLockAcquiredAt = SystemClock.elapsedRealtime()
    }

    private fun refreshWakeLock(now: Long) {
        if (now - wakeLockAcquiredAt >= WAKE_LOCK_REFRESH_MS) acquireWakeLock()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    // ---- notification --------------------------------------------------------------------

    private fun startForegroundSafely(startId: Int): Boolean = try {
        val text = lastNotificationText ?: "감지 준비 중"
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(text, ongoing = true),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            } else {
                0
            },
        )
        lastNotificationText = text
        true
    } catch (t: Throwable) {
        Log.e(TAG, "startForeground failed", t)
        MonitorRepository.update {
            it.copy(running = false, message = "감지 시작 실패(권한 확인): ${t.javaClass.simpleName}")
        }
        if (sessionGen == 0) stopSelfResult(startId)
        false
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "수면 누움 감지", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
        )
    }

    private fun buildNotification(text: String, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_moon)
            .setContentTitle("누움 감지")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
    }

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Posts the pending ongoing text when it changed, at most once per [NOTIFY_MIN_INTERVAL_MS],
     * so motion flickering around the threshold cannot notify several times a second. The
     * watchdog calls this every second, so the last state still lands after the interval.
     */
    private fun flushNotification(now: Long) {
        val text = pendingNotificationText ?: return
        if (text == lastNotificationText) return
        if (now - lastNotifyMs < NOTIFY_MIN_INTERVAL_MS) return
        if (!canNotify()) return
        lastNotifyMs = now
        lastNotificationText = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text, ongoing = true))
    }

    private fun postEndNotification(text: String) {
        if (!canNotify()) return
        getSystemService(NotificationManager::class.java).notify(END_NOTIFICATION_ID, buildNotification(text, ongoing = false))
    }

    companion object {
        private const val TAG = "LieDownMonitor"
        const val ACTION_START = "com.worker.sleeplie.action.START"
        const val ACTION_STOP = "com.worker.sleeplie.action.STOP"
        const val ACTION_CONFIRM_READY = "com.worker.sleeplie.action.CONFIRM_READY"
        const val ACTION_NFC_TAG = "com.worker.sleeplie.action.NFC_TAG"
        const val ACTION_TRIGGER_TEST_NUDGE = "com.worker.sleeplie.action.TRIGGER_TEST_NUDGE"
        const val EXTRA_READY = "ready"
        const val EXTRA_AUTO_START = "auto_start"
        const val EXTRA_NFC_TAG_ID = "nfc_tag_id"

        private const val CHANNEL_ID = "lie_monitor"
        private const val NOTIFICATION_ID = 42
        private const val END_NOTIFICATION_ID = 43
        private val TICK_TOKEN = Any()
        private const val TICK_MS = 1_000L
        /** Sensor silence before the watchdog steps in; tolerates ~1 Hz screen-off batching. */
        private const val STALL_MS = 5_000L
        private const val LPF = 0.8f
        private const val PUBLISH_INTERVAL_MS = 1_000L
        private const val NOTIFY_MIN_INTERVAL_MS = 5_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 15 * 60 * 1000L
        private const val WAKE_LOCK_REFRESH_MS = 10 * 60 * 1000L
        private const val ACTIVE_SESSION_MS = 45 * 60 * 1000L
        const val EVENING_SESSION_MS = 150 * 60 * 1000L
        private const val TEST_SESSION_MS = 5 * 60 * 1000L
        private const val HARD_CAP_MS = 3 * 60 * 60 * 1000L
        private const val SYNC_WAIT_MS = 12_000L

        fun start(context: Context, ready: Boolean, autoStarted: Boolean = false) {
            val i = Intent(context, LieDownMonitorService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_READY, ready)
                .putExtra(EXTRA_AUTO_START, autoStarted)
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LieDownMonitorService::class.java).setAction(ACTION_STOP))
        }

        fun confirmReady(context: Context) {
            context.startService(
                Intent(context, LieDownMonitorService::class.java).setAction(ACTION_CONFIRM_READY)
            )
        }

        fun onNfcTag(context: Context, tagId: String) {
            context.startService(
                Intent(context, LieDownMonitorService::class.java)
                    .setAction(ACTION_NFC_TAG)
                    .putExtra(EXTRA_NFC_TAG_ID, tagId)
            )
        }

        fun triggerTestNudge(context: Context) {
            val i = Intent(context, LieDownMonitorService::class.java).setAction(ACTION_TRIGGER_TEST_NUDGE)
            ContextCompat.startForegroundService(context, i)
        }
    }
}
