# wear-sleep-lie-detector

Galaxy Watch(Wear OS)에서 밤 시간대에 **10분간 누워 가만히 있으면** 전용 알림 채널의 보상 진동과 함께 적립(1회 3,000원)하고, 폰(Termux·Automate)으로 이벤트를 보내는 단독 Wear OS 앱. 다음 날 아침에는 축하 알림과 콘페티로 한 번 더 보상한다.

## 구조

```
app/src/main/java/com/worker/sleeplie/
  detector/   순수 Kotlin 판정 엔진 (Android 의존성 없음, 단위 테스트 대상)
    DetectorConfig.kt       임계값·시간대·밤 키(NightKey)
    LieDownDetector.kt      MotionWindow(가속도 변동) + 자세 분류(착용/수직/움직임/누움정지)
    LieDownStateMachine.kt  10분 유지 상태 머신(유예·리셋·중단 예산·준비 게이트·밤당 1회)
  data/Ledger.kt            적립 규칙(LedgerLogic)·Webhook URL 검증(순수 Kotlin)
  data/Stores.kt            SharedPreferences 설정·적립 장부·Webhook outbox, 공유 StateFlow
  service/LieDownMonitorService.kt  포그라운드 서비스(health), 센서 구독, 1초 워치독, WakeLock
  reward/RewardNotifier.kt          로컬 적립 → (신규일 때만) 보상 알림·아침 보상 예약·Webhook·Wearable 메시지
  reward/RewardAlerts.kt            보상 알림 채널 2개(취침·아침), 알림 게시·진동 폴백, 채널 설정 화면 열기
  reward/MorningReward.kt           아침 알람 예약·수신(재부팅 재예약 포함), 콘페티 재생 수령
  reward/MorningRewardLogic.kt      아침 보상 자격·중복 방지, 진동 폴백 정책(순수 Kotlin)
  reward/RewardPayload.kt           전송 JSON(순수 Kotlin)
  reward/RewardSoundPolicy.kt       보상 효과음 재생 판정(토글·벨소리 모드·방해 금지·감지 중, 순수 Kotlin)
  reward/RewardSoundPlayer.kt       효과음 1회 재생(MediaPlayer, 알림 오디오 속성, 종료 즉시 release)
  ui/MainScreen.kt, StatusText.kt   원형 화면 Compose UI, 상태·알림 문구
  ui/ConfettiPhysics.kt             달성 콘페티 파티클 모델(순수 Kotlin)
  ui/ConfettiBurstOverlay.kt        Canvas + withFrameNanos 1회 재생 오버레이
app/src/main/res/raw/               morning_reward_confetti.ogg(아침), bedtime_relief_plagal.ogg(취침)
app/src/test/...                    엔진·장부·페이로드·문구·효과음 정책 단위 테스트
```

## 판정 규칙

| 항목 | 기본값 |
|---|---|
| 착용 | `TYPE_LOW_LATENCY_OFFBODY_DETECT`. 첫 이벤트 전에는 미확인(계수 보류). `BODY_SENSORS` 거부·등록 실패 시 착용 확인이 안 되므로 세션을 바로 끝내고 상태 줄 아래에 이유를 띄운다. 센서가 아예 없는 기기만 착용으로 간주(디버그 줄 `O(센서없음)`) |
| 수평 | `TYPE_GRAVITY`의 팔뚝 축 `\|X\|` < 7.5 m/s²(아래 실측 보정). 서서 팔을 내리면 `\|X\|`가 크고(수직), 누우면 손목을 돌려도 `\|X\|`가 작다. 중력 센서가 없거나 등록 실패, 또는 중력 이벤트가 5초 이상 끊기면 가속도 저역통과로 대체(멈춘 중력 값은 쓰지 않음) |
| 정지 | 최근 4초 가속도 축별 분산 합의 제곱근 < 0.40 m/s². 호흡·미세한 떨림은 통과, 타이핑·스크롤·걷기는 차단. 창 안에 표본이 4개 이상이어야 판정(화면이 꺼져 1 Hz로 느려져도 `대기`에 머물지 않음) |
| 목표 | 600초(10분) 누워 정지 (테스트 모드 15초). 일시정지 시간은 적립하지 않으므로 정지 시간만 600초를 채워야 한다 |
| 짧은 뒤척임 | 움직임·자세 이탈은 일시정지(그 시간은 적립 안 함), 30초 넘으면 화면에 `곧 초기화` |
| 리셋 | 한 번의 중단이 60초 이상(정지로 돌아온 순간에도 검사), 한 구간의 중단 합계가 180초 초과, 센서 공백 60초 이상, 워치를 벗음(즉시) |
| 센서 공백 | 평가 간격 30초 이상은 중단으로 처리(적립 없음), 60초 이상은 리셋 |

### 실측 보정 (Galaxy Watch, 2026-12-01)

| 자세 | X | Y | Z | `\|X\|` | 판정(임계 7.5) |
|---|---|---|---|---|---|
| 서서 팔 내림 | -8.5 | -4.5 | 1.7 | 8.5 | 수직 |
| 바로 누움 | 0.4 | -3.8 | 9.0 | 0.4 | 누움 |
| 왼쪽으로 누움 | -0.5 | 1.5 | -9.7 | 0.5 | 누움 |
| 오른쪽으로 누움 (1) | -4.2 | 1.5 | 8.7 | 4.2 | 누움 |
| 오른쪽으로 누움 (2) | -6.3 | 5.3 | 5.3 | 6.3 | 누움 |

- 예전 자세 임계 5.0은 오른쪽으로 누운 `|X| = 6.3`을 수직으로 잘못 판정했다. 7.5는 6.3(누움)과 8.5(서서 팔 내림) 사이를 가른다.
- 예전 값(정지 0.25, 유예 20초, 리셋 30초, 중단 예산 60초)으로는 잠들기 전 뒤척임 때문에 10분 유지가 자주 깨졌다. 지금은 유예 30초, 리셋 60초, 중단 예산 180초다. 일시정지 시간은 여전히 적립하지 않는다.
- 하드웨어 중력 센서와 착용 감지 센서(디버그 줄 `착용 O`)는 정상 동작을 확인했다.
- 단위 테스트(`LieDownStateMachineTest`)가 위 실측값으로 자세 판정과 10분 파이프라인을 검증한다.
| 준비 게이트 | 기본 ON. `감지 시작` 후 `잘 준비 완료` 칩을 눌러야 계수 시작. OFF면 바로 계수 |
| 활성 시간대 | 23:00~01:30에 시작한 연속 구간만 인정(시작 후엔 01:30을 넘겨도 완료 가능) |
| 밤당 1회 | 밤 키 = (시각 − 6시간)의 날짜. 06:00~익일 06:00이 한 밤(그 안의 18:00~익일 06:00이 한 키로 묶임) |

세션 운영:

- 시작 시 오늘 밤 이미 적립했으면 센서·WakeLock을 켜지 않고 바로 끝낸다.
- 세션 상한은 활성 시간대 안에서 보낸 45분(테스트 5분)이다. 시간대 밖 대기(준비 체크 대기 포함)는 차감하지 않으며, 전체 경과 3시간이 상한이다. 계수·일시정지 중이면 종료를 미루되 상한마다 최대 14분(목표 10분 + 중단 예산 3분 + 여유 1분)까지만 미룬다. 시간대 안에 머문 뒤 시간대를 벗어나면 다음 날 창을 기다리지 않고 바로 끝낸다. 시간 초과로 끝나면 짧은 진동 1회와 알림을 남긴다.
- 1초 워치독이 센서 콜백이 멈춰도 타임아웃·WakeLock·상태를 갱신한다. 가속도·중력이 모두 5초 이상 끊기면 마지막 표본 시각부터 중단으로 보아 60초 공백 리셋이 제때 일어난다. 5초는 화면이 꺼진 동안 Wear OS가 센서를 1 Hz 안팎으로 묶어 보내도 공백으로 오인하지 않는 값이다.
- 달성 즉시 `감지 중지` 칩을 숨기고, 달성 뒤 들어온 중지·준비 완료는 결과를 덮지 않는다. 화면의 `오늘 성공`은 장부 저장이 끝난 뒤에만 뜨고, 저장 실패면 `달성했지만 저장 실패`로 표시한다.
- WakeLock은 15분 타임아웃으로 잡고 세션 중에만 10분마다 갱신, 종료 시 해제한다.
- 진행 알림은 문구가 바뀔 때만, 최소 5초 간격으로 다시 게시한다(분 단위 문구).
- 달성(테스트 모드 포함) 순간 화면 중앙에서 콘페티·불꽃놀이가 약 2.8초 1회 퍼진 뒤 중력으로 떨어지며 사라진다. 흰 플래시 없이 어두운 배경에 골드·코랄·민트·라벤더 파티클만 쓰고, 끝나면 프레임 요청을 멈춘다. 화면이 꺼진 동안 달성했으면 10분 안에 앱을 다시 볼 때 한 번 재생하고, 그보다 늦으면 건너뛴다.
- 테스트 모드는 시간대·밤당 제한을 무시하고, 누적 금액에 더하지 않으며 화면에 `테스트 성공! (적립 없음)`, JSON에 `"test":true`를 표시한다.

## 보상 진동 채널

달성(테스트 포함) 진동은 앱이 직접 울리지 않고 **`취침 누움 달성 보상`(`sleep_reward_bedtime`) 알림 채널**로 게시한다. 기본값은 무음, 중요도 기본(진동은 울리되 화면을 띄우는 팝업은 없음), 짧-짧-길 패턴(`0, 80, 120, 80, 180, 220` ms)이다.

- 패턴 바꾸기: 앱의 `보상 진동 설정` 칩 → 채널 설정 화면(없는 기기는 앱 알림 설정 → 앱 정보 순으로 대체)에서 진동·소리를 바꾼다. Android는 채널을 처음 만들 때만 앱의 기본 패턴을 쓰고 이후에는 사용자 설정을 따르므로, 앱을 업데이트해도 바꾼 값이 유지된다(기본 패턴으로 돌리려면 앱 데이터 삭제).
- 알림 권한이 없거나 앱 알림이 꺼져 있으면 예전처럼 약한 진동 2회를 직접 울린다.
- 방해 금지·취침 모드에서는 채널 진동이 막히므로 알림을 남기면서 약한 진동 2회도 직접 울린다. 채널 진동을 끈 경우, 채널 중요도가 기본 미만인 경우, 채널이 방해 금지 예외(우선순위 허용)인 경우는 직접 진동을 울리지 않는다(이중 진동 방지).
- 직접 진동은 알림 용도(`USAGE_NOTIFICATION`) 속성으로 울려, 화면이 꺼진 백그라운드에서도 무시되지 않게 한다.
- 채널 자체를 끄면 보상 알림·진동 모두 울리지 않는다(적립은 그대로).
- 채널 진동은 세기(진폭)를 지정할 수 없어 기기 기본 세기로 울린다. 너무 세면 채널 설정에서 약한 패턴을 고른다.

## 아침 기상 보상

실제 적립(테스트 제외)된 밤의 다음 날 아침에 한 번 더 축하한다.

- **아침 알림**: `아침 보상 알림 07:10` 토글(기본 ON)이 켜져 있으면 다음 날 07:10에 `기상 아침 보상`(`sleep_reward_morning`) 채널로 `어젯밤 일찍 눕기 성공! +3,000원 적립됨 (누적 N원)`을 띄운다. `setAndAllowWhileIdle` 비정확 알람이라 별도 권한(`SCHEDULE_EXACT_ALARM`)이 필요 없고 Doze 중에도 울리지만 몇 분 늦을 수 있다. 13:00이 지나 도착한 알람은 버린다. 재부팅·앱 업데이트·시각/시간대 변경 뒤에는 아직 못 받은 아침 보상이 있을 때만 다시 예약하고, 앱을 열 때도 재예약한다(강제 종료로 지워진 알람 복구). 적립 장부에 아침 상태보다 새로운 밤이 있으면(적립 직후 프로세스 종료) 그 밤으로 자동 복구한다.
- 토글·시각은 알람이 울릴 때 저장된 최신 설정으로 다시 판단한다. 감지 중에 토글을 끄면 그 밤은 소모하지 않고 알람만 취소하며, 시간대 변경 등으로 목표 시각 전에 울리면 다시 예약한다.
- 아침 알림은 방해 금지 중이어도 직접 진동을 울리지 않는다(채널 설정·OS 방해 금지를 따름). 알림 권한이 없거나 아침 채널이 꺼져 있으면 알림을 보내지 않고 그 밤을 남겨 두며, 디버그 줄에 `아침 알림 차단됨(앱 열람 시 축하)`가 뜬다.
- 05:00~06:00처럼 아침 창 안에서 달성했으면 달성 후 3시간이 지나야 알람·앱 열기 축하가 나간다(07:10 설정이어도 05:10 달성이면 08:10). 알림 탭으로 들어온 경우는 바로 재생한다.
- **콘페티 재생**: 아침 알림을 탭하거나(그날 언제든) 05:00~13:00에 앱을 열면 콘페티를 한 번 다시 터뜨리고 상단에 `좋은 아침! 어젯밤 +3,000원 획득`을 띄운다. 밤마다 한 번만 재생하며, 알람보다 먼저 앱을 열어 축하를 봤으면 그날 알림은 보내지 않고 이미 뜬 아침 알림도 지운다. 배너는 앱 화면을 벗어나면 사라진다. 최근 앱 목록에서 다시 연 경우는 예전 탭으로 치지 않는다. 토글을 꺼도 앱 열기 재생은 동작한다.
- 화면 잠금 해제(`USER_PRESENT`) 트리거는 Android 8+에서 매니페스트 등록이 막혀 쓰지 않았다.
- **미리보기**: `아침 보상 미리보기` 칩은 저장 상태를 건드리지 않고 아침 알림과 콘페티·배너(효과음 토글 ON이면 효과음도)를 바로 보여 준다. 그 알림을 탭해도 다시 재생된다. 미리보기·테스트 알림은 실제 알림과 다른 ID(46·47)를 써서 읽지 않은 실제 알림을 덮지 않는다. 감지 중에는 진동이 움직임 센서를 건드리지 않도록 칩이 비활성화된다.
- 디버그 영역 맨 아래에 `아침 보상 예약 12-01 07:10`, `아침 보상 알림 보냄` 같은 상태가 표시된다.

## 보상 효과음

진동·콘페티와 별개로 짧은 효과음을 한 번 낼 수 있다. 소리는 알림 오디오 속성(`USAGE_NOTIFICATION`, `CONTENT_TYPE_SONIFICATION`)으로 재생해 기기의 알림 볼륨을 따른다.

| 토글 | 기본 | 음원(`res/raw/`) | 재생 볼륨 | 재생 시점 |
|---|---|---|---|---|
| `아침 보상 효과음` | ON | `morning_reward_confetti.ogg`(콘페티 하프, 약 1.8초) | 0.85 | 아침 콘페티가 실제로 터질 때: 05:00~13:00 앱 열기·아침 알림 탭으로 축하를 받을 때, `아침 보상 미리보기` 칩, 미리보기 알림 탭 |
| `취침 안도 효과음` | OFF | `bedtime_relief_plagal.ogg`(벨벳 피아노 변격 종지, 약 2.4초) | 0.40 | 밤 10분 누움 달성(테스트 모드 포함)으로 새로 적립 처리될 때. 이미 적립된 밤·저장 실패에서는 울리지 않음 |

- 다음 조건을 모두 통과할 때만 재생한다(`RewardSoundPolicy`): 해당 토글 ON, 벨소리 모드가 소리(`RINGER_MODE_NORMAL`, 진동·무음이면 생략), 방해 금지가 꺼져 있거나 해당 보상 채널이 방해 금지 예외, 감지 세션이 진행 중이 아님(소리·스피커 떨림이 움직임 센서를 건드리지 않게 하는 미리보기 칩 비활성화와 같은 규칙). 달성 순간에는 센서 구독을 먼저 끊고 `running=false`로 바꾼 뒤 적립을 처리하므로 취침 효과음은 이 조건에 막히지 않는다.
- 토글은 재생 순간 저장된 최신 설정으로 다시 읽는다(세션 시작 때의 설정 사본을 쓰지 않음).
- 재생이 끝나거나 오류가 나면 `MediaPlayer`를 바로 해제하고, 어떤 예외도 로그만 남기고 삼킨다(소리 실패가 적립·알림·콘페티를 막지 않음).
- 음원은 WAV 원본(`07_watch_morning_confetti_harp.wav`, `09_night_velvet_piano_plagal.wav`)을 `ffmpeg -c:a libvorbis -q:a 5 -ar 48000`으로 바꾼 것이다(각 약 40KB·32KB).

## 빌드

`local.properties`(git 제외)에 SDK 경로를 둔다.

```
sdk.dir=C\:\\Users\\<사용자>\\AppData\\Local\\Android\\Sdk
```

```powershell
.\gradlew.bat :app:testDebugUnitTest   # 단위 테스트
.\gradlew.bat :app:assembleDebug       # app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat :app:lintDebug
```

macOS·Linux에서는 `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`.

Java 17, AGP 8.7.3, Kotlin 2.0.21, Gradle 8.13, compileSdk/targetSdk 35, minSdk 30.

### GitHub Actions

`.github/workflows/android.yml`은 수동 실행(`workflow_dispatch`) 전용이며, GitHub Actions 탭 또는 `gh workflow run android.yml`로 실행하면 JDK 17로 `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`를 돌린다. 결과 APK는 워크플로 실행 화면의 Artifacts에서 `app-debug`로 받을 수 있고, 테스트·lint 보고서는 `reports`로 올라간다(실패한 실행에서도 업로드). 받은 `app-debug.apk`는 아래 `adb install -r`로 바로 덮어 설치한다. `applicationId`가 `com.worker.sleeplie`로 그대로라 기존 설치·적립 장부가 유지된다. 단, 디버그 서명 키가 다르면(CI 러너의 디버그 키와 PC의 디버그 키는 서로 다름) `INSTALL_FAILED_UPDATE_INCOMPATIBLE`이 나므로, 그때는 같은 PC에서 빌드한 APK를 쓰거나 앱을 지우고 다시 설치한다(앱 데이터가 지워짐).

## Galaxy Watch 무선 ADB 설치

1. 워치 `설정 > 워치 정보 > 소프트웨어 정보 > 소프트웨어 버전`을 5번 탭해 개발자 옵션을 켠다.
2. `설정 > 개발자 옵션`에서 `ADB 디버깅`, `무선 디버깅`을 켠다(PC와 같은 Wi-Fi).
3. `무선 디버깅 > 새 기기 페어링`에 나온 IP:포트와 코드로 페어링 후 연결한다.

```powershell
adb pair 192.168.0.23:41235 123456
adb connect 192.168.0.23:38765      # 무선 디버깅 화면의 IP:포트
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

처음 `감지 시작`을 누르면 알림·신체 센서 권한을 묻는다. 신체 센서를 거부하면 착용 확인이 안 되므로 감지가 바로 끝나고 이유가 표시된다.

## 테스트 모드

1. `15초 테스트 모드`를 켠다(감지 중에는 토글 잠김).
2. `감지 시작` → (준비 체크 ON이면) `잘 준비 완료`를 누르고 팔을 평평하게 놓은 채 가만히 둔다.
3. 약 16초 뒤 보상 채널 진동(짧-짧-길)과 `테스트 성공! (적립 없음)`이 뜬다. 디버그 줄의 `X/Y/Z`(자세는 `|X|` 사용)·`움직임`·`착용` 값으로 임계값을 점검한다. 셋째 줄 `자세 …`는 마지막 판정 결과다: `누움`(계수 중), `움직임`(움직임 0.40 이상, 일시정지), `수직`(`|X|` 7.5 이상, 일시정지), `미착용`(즉시 리셋), `대기`(착용 미확인·표본 부족 등 데이터 대기), `-`(아직 판정 없음).

## 폰 연동

### Webhook URL 설정

디버그 빌드에서만 ADB로 넣을 수 있다(`http`/`https`와 호스트가 있는 URL만 허용, 빈 값이면 전송 생략).

```powershell
adb shell am start -n com.worker.sleeplie/.MainActivity --es webhook_url "http://192.168.0.10:8765/reward"
```

달성 시 이 주소로 아래 JSON을 POST한다(연결·응답 각 5초 타임아웃). 보내기 전에 outbox에 저장하고 2xx 응답을 받아야 지운다. 실패한 건은 다음 앱 실행이나 세션 시작 때 다시 보낸다. 408·429를 뺀 4xx는 재전송해도 소용없으므로 바로 버린다. 한 건당 최대 10회·7일까지 재시도하고 outbox는 최대 20건(넘치면 오래된 것부터 버림)이다. 테스트 모드 달성은 outbox에 넣지 않고 한 번만 보낸다. 결과는 화면 맨 아래 Webhook 줄 밑에 `Webhook HTTP 200`처럼 따로 표시돼 착용 경고·종료 사유를 덮지 않는다.

```json
{"event":"sleep_lie_reward","nightKey":"2026-11-30","achievedAt":"2026-11-30T23:52:10+09:00","amountKrw":3000,"totalKrw":9000,"test":false}
```

재전송 때문에 같은 이벤트가 두 번 올 수 있으니 수신 쪽은 `nightKey`로 중복을 거른다. 워치가 폰 IP에 닿아야 하므로 워치와 폰을 같은 Wi-Fi에 둔다. 블루투스만 연결된 상태에서 폰의 LAN IP로 가는지는 확인하지 않았다.

### Termux 수신기 예시

```python
# ~/sleep_reward_server.py  (python ~/sleep_reward_server.py)
import json, pathlib, subprocess
from http.server import BaseHTTPRequestHandler, HTTPServer

SEEN = pathlib.Path.home() / ".sleep_reward_seen"   # 처리한 nightKey 목록

class H(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode("utf-8")
        data = json.loads(body)
        self.send_response(200); self.end_headers(); self.wfile.write(b"ok")

        if data.get("test"):
            subprocess.run(["termux-notification", "-t", "수면 보상 테스트", "-c", "적립 없음"])
            return
        seen = set(SEEN.read_text().split()) if SEEN.exists() else set()
        if data["nightKey"] in seen:
            return  # 재전송된 중복
        SEEN.write_text("\n".join(sorted(seen | {data["nightKey"]})))
        subprocess.run(["termux-notification", "-t", "수면 보상",
                        "-c", f"+{data['amountKrw']}원 (누적 {data['totalKrw']}원)"])
        # Automate로 넘기기: Automate의 'Broadcast receive' 블록에서 action을 받는다
        subprocess.run(["am", "broadcast", "-a", "com.worker.sleeplie.REWARD", "--es", "json", body])

HTTPServer(("0.0.0.0", 8765), H).serve_forever()
```

Automate 쪽은 `Broadcast receive`(action `com.worker.sleeplie.REWARD`) 블록에서 extra `json`을 읽어 이후 흐름(가계부 기록 등)을 잇는다.

### Wearable 메시지

`Wearable.getMessageClient`로 `/sleep_lie_reward` 경로에 같은 JSON을 보낸다. Data Layer 메시지는 **같은 applicationId·같은 서명 키**의 폰 앱만 받으므로, 폰 동반 앱을 만들기 전까지는 Automate·Termux가 받지 못한다(연결 노드가 없으면 조용히 건너뜀, 재전송 없음).

## 알려진 한계

- 책상에 팔을 올려 둔 채 **움직이지 않으면**(영상 시청 등) 누움과 구분하지 못한다. 준비 게이트와 시간대가 주 방어선이다.
- 자세 임계값 7.5 m/s²는 Galaxy Watch 한 대의 실측(위 표) 기준이다. 오른쪽으로 누운 값이 4.2~6.3으로 자세에 따라 크게 달랐으므로, 다른 기기·착용 손목에서는 디버그 줄 값으로 다시 확인한다. 움직임 임계값 0.40 m/s²는 아직 합성 데이터 기준이다.
- 팔을 비스듬히 든 채 가만히 있는 자세(`|X|` 7.5 미만)도 수평으로 본다. 임계를 올린 대가이며, 준비 게이트·시간대·움직임 판정이 함께 막는다.
- 활성 시간대 밖에서 시작하면 시간대가 열릴 때까지 WakeLock을 잡고 기다린다(최대 3시간, 시간대를 이미 거쳤다면 바로 종료).
- 달성 후 서비스는 폰 전송을 최대 12초 기다린 뒤 종료한다. Webhook은 outbox로 재전송되지만 Wearable 메시지는 재전송하지 않는다.
- Wear OS Ongoing Activity API는 쓰지 않았다(일반 진행 중 알림만 표시).
