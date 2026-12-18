package com.worker.sleeplie.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Switch
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.ToggleChip
import com.worker.sleeplie.data.Celebration
import com.worker.sleeplie.data.LedgerState
import com.worker.sleeplie.data.MonitorUiState
import com.worker.sleeplie.data.SettingsState
import com.worker.sleeplie.data.WearMode
import com.worker.sleeplie.detector.NightKey
import com.worker.sleeplie.detector.Phase
import com.worker.sleeplie.nudge.NudgePhase
import com.worker.sleeplie.nudge.NudgeSnapshot
import com.worker.sleeplie.reward.MorningRewardLogic
import com.worker.sleeplie.schedule.NightAutoStartLogic
import java.time.LocalDateTime

@Composable
fun MainScreen(
    state: MonitorUiState,
    ledger: LedgerState,
    settings: SettingsState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onConfirmReady: () -> Unit,
    onSettingsChange: (SettingsState) -> Unit,
    celebration: Celebration? = null,
    onCelebrationDone: (Long) -> Unit = {},
    onOpenRewardVibration: () -> Unit = {},
    onPreviewMorning: () -> Unit = {},
    nfcRegistering: Boolean = false,
    onNfcRegisterToggle: () -> Unit = {},
    onClearNfcTags: () -> Unit = {},
    onTestNudge: () -> Unit = {},
) {
    val listState = rememberScalingLazyListState()
    val nightKey = NightKey.of(LocalDateTime.now())
    val achievedTonight = ledger.lastRewardNightKey == nightKey
    val nudge = state.nudge
    val nudgeActive = nudge?.phase == NudgePhase.ACTIVE
    val status = StatusText.statusLine(
        state.snapshot, state.running, achievedTonight, settings.rewardAmountKrw, nightKey, state.rewardCommit,
    )

    MaterialTheme {
        Scaffold(
            timeText = { TimeText() },
            positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
        ) {
            ScalingLazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
                state.morningBanner?.let { banner ->
                    item {
                        Text(
                            banner,
                            style = MaterialTheme.typography.caption1,
                            color = MaterialTheme.colors.secondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        )
                    }
                }
                if (nudgeActive && nudge != null) {
                    item {
                        Text(
                            "취침 전환 검증 ${nudge.checkpointLabel ?: ""} · 단계 ${nudge.tier}/4",
                            style = MaterialTheme.typography.caption1,
                            color = MaterialTheme.colors.secondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        )
                    }
                    item {
                        Text(
                            nudgeProgressLine(nudge),
                            style = MaterialTheme.typography.caption3,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
                    if (nudge.offBodyPaused) {
                        item {
                            Text(
                                "미착용: 진동·검증 일시정지",
                                style = MaterialTheme.typography.caption3,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                    }
                }
                item {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.title3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                // Session messages (sensor/permission errors, timeouts) sit right under the status.
                state.message?.let { msg ->
                    item {
                        Text(
                            msg,
                            style = MaterialTheme.typography.caption2,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
                }
                item {
                    Text(
                        text = "누적 ${StatusText.won(ledger.totalKrw)} · ${ledger.rewardCount}회",
                        style = MaterialTheme.typography.caption1,
                        textAlign = TextAlign.Center,
                    )
                }
                item {
                    if (state.running) {
                        Chip(
                            onClick = onStop,
                            label = {
                                Text(if (nudgeActive) "전환 검증 중 (버튼 해제 불가)" else "감지 중지")
                            },
                            secondaryLabel = if (nudgeActive) {
                                { Text("30초 보행·NFC·15초 눕기로 해제") }
                            } else {
                                null
                            },
                            colors = ChipDefaults.secondaryChipColors(),
                            enabled = !nudgeActive,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Chip(
                            onClick = onStart,
                            label = { Text("감지 시작") },
                            secondaryLabel = if (settings.requireReadyCheck) {
                                { Text("시작 후 잘 준비 완료 탭") }
                            } else {
                                null
                            },
                            colors = ChipDefaults.primaryChipColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (state.running && state.snapshot?.phase == Phase.WAITING_READY) {
                    item {
                        Chip(
                            onClick = onConfirmReady,
                            label = { Text("잘 준비 완료") },
                            secondaryLabel = { Text("양치·준비 끝났으면 탭") },
                            colors = ChipDefaults.primaryChipColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                item {
                    SettingToggle("15초 테스트 모드", settings.testMode, enabled = !state.running) {
                        onSettingsChange(settings.copy(testMode = it))
                    }
                }
                item {
                    SettingToggle("준비 체크 필수", settings.requireReadyCheck, enabled = !state.running) {
                        onSettingsChange(settings.copy(requireReadyCheck = it))
                    }
                }
                item {
                    SettingToggle("시간대 무시(수동)", settings.ignoreActiveWindow, enabled = !state.running) {
                        onSettingsChange(settings.copy(ignoreActiveWindow = it))
                    }
                }
                item {
                    val t = NightAutoStartLogic.alarmTime(settings.autoStartMinuteOfDay)
                    SettingToggle("%02d:%02d 자동 시작".format(t.hour, t.minute), settings.autoStartEnabled, enabled = true) {
                        onSettingsChange(settings.copy(autoStartEnabled = it))
                    }
                }
                item {
                    SettingToggle("저녁 전환 햅틱 (23:00·23:45)", settings.eveningNudgeEnabled, enabled = true) {
                        onSettingsChange(settings.copy(eveningNudgeEnabled = it))
                    }
                }
                item {
                    Chip(
                        onClick = onNfcRegisterToggle,
                        label = { Text("NFC 태그 등록 (${settings.registeredNfcTagIds.size}개)") },
                        secondaryLabel = {
                            Text(if (nfcRegistering) "워치를 태그에 대세요 (누르면 취소)" else "누르면 등록 대기")
                        },
                        colors = if (nfcRegistering) ChipDefaults.primaryChipColors() else ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (settings.registeredNfcTagIds.isNotEmpty()) {
                    item {
                        Chip(
                            onClick = onClearNfcTags,
                            label = { Text("NFC 태그 초기화") },
                            secondaryLabel = { Text("임의 태그로 해제 허용") },
                            colors = ChipDefaults.secondaryChipColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                item {
                    Chip(
                        onClick = onTestNudge,
                        label = { Text("전환 햅틱 테스트") },
                        secondaryLabel = { Text("1단계 진동으로 검증 해제 체험") },
                        colors = ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    val t = MorningRewardLogic.alarmTime(settings.morningMinuteOfDay)
                    SettingToggle("아침 보상 알림 %02d:%02d".format(t.hour, t.minute), settings.morningRewardEnabled, enabled = true) {
                        onSettingsChange(settings.copy(morningRewardEnabled = it))
                    }
                }
                item {
                    SettingToggle("아침 보상 효과음", settings.morningSoundEnabled, enabled = true) {
                        onSettingsChange(settings.copy(morningSoundEnabled = it))
                    }
                }
                item {
                    SettingToggle("취침 안도 효과음", settings.bedtimeSoundEnabled, enabled = true) {
                        onSettingsChange(settings.copy(bedtimeSoundEnabled = it))
                    }
                }
                item {
                    Chip(
                        onClick = onOpenRewardVibration,
                        label = { Text("보상 진동 설정") },
                        secondaryLabel = { Text("알림 채널에서 패턴 변경") },
                        colors = ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    // Disabled while monitoring: the preview's vibration would move the motion sensor.
                    Chip(
                        onClick = onPreviewMorning,
                        label = { Text("아침 보상 미리보기") },
                        secondaryLabel = {
                            Text(if (state.running) "감지 중에는 사용 불가" else "알림·콘페티·효과음 확인(적립 없음)")
                        },
                        colors = ChipDefaults.secondaryChipColors(),
                        enabled = !state.running,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    Text(
                        debugLine(state),
                        style = MaterialTheme.typography.caption3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                item {
                    Text(
                        text = if (settings.webhookUrl.isBlank()) "Webhook 미설정" else "Webhook ${settings.webhookUrl}",
                        style = MaterialTheme.typography.caption3,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                state.webhookStatus?.let { s ->
                    item { Text(s, style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center) }
                }
                state.morningStatus?.let { s ->
                    item { Text(s, style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center) }
                }
                state.autoStartStatus?.let { s ->
                    item { Text(s, style = MaterialTheme.typography.caption3, textAlign = TextAlign.Center) }
                }
            }
            CelebrationLayer(celebration, onCelebrationDone)
        }
    }
}

/** Plays a fresh celebration once; a stale one (app opened much later) is consumed silently. */
@Composable
private fun CelebrationLayer(celebration: Celebration?, onDone: (Long) -> Unit) {
    if (celebration == null) return
    // Decided once per celebration, so a recomposition mid-animation cannot flip it to stale.
    val fresh = remember(celebration.id) { celebration.isFresh(SystemClock.elapsedRealtime()) }
    if (fresh) {
        ConfettiBurstOverlay(burstId = celebration.id, onFinished = { onDone(celebration.id) })
    } else {
        LaunchedEffect(celebration.id) { onDone(celebration.id) }
    }
}

@Composable
private fun SettingToggle(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    ToggleChip(
        checked = checked,
        onCheckedChange = onChange,
        label = { Text(label) },
        toggleControl = { Switch(checked = checked, enabled = enabled) },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun nudgeProgressLine(n: NudgeSnapshot): String {
    val walk = "${n.walkElapsedMs / 1000}/${n.walkTargetMs / 1000}초"
    val lie = "${n.lieElapsedMs / 1000}/${n.lieTargetMs / 1000}초"
    return "보행 $walk · 누움 $lie · NFC 스캔"
}

/**
 * Three lines: gravity on all three axes (posture uses |X|), motion and wear state, then the
 * posture class of the last evaluation (why counting is running, paused or waiting).
 */
private fun debugLine(state: MonitorUiState): String {
    val posture = "자세 " + StatusText.postureLabel(state.snapshot?.posture)
    val d = state.debug ?: return "X - Y - Z -\n움직임 - · 착용 -\n$posture"
    fun f(v: Float?) = v?.let { "%.1f".format(it) } ?: "-"
    val m = d.motionLevel?.let { "%.2f".format(it) } ?: "-"
    val worn = when (d.wearMode) {
        WearMode.BLOCKED -> "?(권한)"
        WearMode.NO_SENSOR_FALLBACK -> "O(센서없음)"
        WearMode.SENSOR -> when (d.worn) {
            null -> "?(확인 중)"
            true -> "O"
            false -> "X"
        }
    }
    val g = if (d.hasGravitySensor) "" else "~"
    return "${g}X ${f(d.gravityX)} Y ${f(d.gravityY)} Z ${f(d.gravityZ)}\n움직임 $m · 착용 $worn\n$posture"
}
