package com.worker.sleeplie.ui

import com.worker.sleeplie.data.RewardCommit
import com.worker.sleeplie.detector.DetectorSnapshot
import com.worker.sleeplie.detector.Phase
import com.worker.sleeplie.detector.PostureClass
import com.worker.sleeplie.nudge.NudgePhase
import com.worker.sleeplie.nudge.NudgeSnapshot
import java.text.NumberFormat
import java.util.Locale

/** Pure formatting helpers for the watch UI and notification (unit-testable). */
object StatusText {

    const val TEST_SUCCESS = "테스트 성공! (적립 없음)"

    fun won(amount: Int): String = NumberFormat.getIntegerInstance(Locale.KOREA).format(amount) + "원"

    fun mmss(seconds: Int): String = "%02d:%02d".format(seconds / 60, seconds % 60)

    const val SAVING = "달성! 저장 중"
    const val COMMIT_FAILED = "달성했지만 저장 실패"

    private fun success(amountKrw: Int) = "오늘 성공! +${won(amountKrw)}"

    /**
     * @param achievedTonight ledger says the current night was credited
     * @param currentNightKey night key of "now"; an ACHIEVED snapshot from another night is ignored
     * @param rewardCommit ledger outcome of the achievement; success is shown only once saved
     */
    fun statusLine(
        snapshot: DetectorSnapshot?,
        running: Boolean,
        achievedTonight: Boolean,
        amountKrw: Int,
        currentNightKey: String?,
        rewardCommit: RewardCommit? = null,
    ): String {
        if (snapshot != null && snapshot.phase == Phase.ACHIEVED && snapshot.nightKey == currentNightKey) {
            return when {
                rewardCommit == RewardCommit.FAILED -> COMMIT_FAILED
                rewardCommit == RewardCommit.SAVED -> if (snapshot.testMode) TEST_SUCCESS else success(amountKrw)
                // Commit not answered yet: only the ledger may confirm a normal-mode success.
                !snapshot.testMode && achievedTonight -> success(amountKrw)
                else -> SAVING
            }
        }
        if (!running || snapshot == null || snapshot.phase == Phase.ACHIEVED) {
            return if (achievedTonight) success(amountKrw) else "대기"
        }
        val progress = "${mmss(snapshot.elapsedSeconds)} / ${mmss(snapshot.targetSeconds)}"
        return when (snapshot.phase) {
            Phase.COUNTING -> "감지 중 $progress"
            Phase.PAUSED -> if (snapshot.resetWarning) "곧 초기화 $progress" else "일시정지 $progress"
            else -> phaseLabel(snapshot.phase)
        }
    }

    /** Coarse text for the ongoing notification, so it changes rarely (no per-second notify). */
    fun notificationLine(snapshot: DetectorSnapshot, nudge: NudgeSnapshot? = null): String {
        if (nudge?.phase == NudgePhase.ACTIVE) {
            return "취침 전환 검증 중 (단계 ${nudge.tier}/4)"
        }
        return when (snapshot.phase) {
            Phase.COUNTING ->
                if (snapshot.targetSeconds >= 60) "감지 중 ${snapshot.elapsedSeconds / 60}/${snapshot.targetSeconds / 60}분"
                else "감지 중 (테스트)"
            Phase.PAUSED -> "일시정지"
            Phase.ACHIEVED -> if (snapshot.testMode) TEST_SUCCESS else "오늘 성공!"
            else -> phaseLabel(snapshot.phase)
        }
    }

    /**
     * Short posture label for the debug area, so the wearer sees why counting is running,
     * paused or waiting. null means no evaluation yet.
     */
    fun postureLabel(posture: PostureClass?): String = when (posture) {
        null -> "-"
        PostureClass.LYING_STILL -> "누움"
        PostureClass.MOVING -> "움직임"
        PostureClass.UPRIGHT -> "수직"
        PostureClass.OFF_BODY -> "미착용"
        PostureClass.NO_DATA -> "대기"
    }

    private fun phaseLabel(phase: Phase): String = when (phase) {
        Phase.IDLE -> "대기"
        Phase.WAITING_READY -> "잘 준비 완료를 눌러 주세요"
        Phase.OUTSIDE_WINDOW -> "활성 시간 아님(23:00~01:30)"
        Phase.WAITING_POSTURE -> "누우면 감지 시작"
        Phase.COUNTING -> "감지 중"
        Phase.PAUSED -> "일시정지"
        Phase.ACHIEVED -> "성공"
        Phase.ALREADY_DONE -> "오늘은 이미 적립함"
    }
}
