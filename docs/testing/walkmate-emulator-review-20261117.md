# WalkMate 에뮬레이터 검증 결과

기준일: 2026-11-17 (한국 시간). [Draft PR #4](https://github.com/ddobagih/Hanium_Dreamup/pull/4). 사용자의 요청에 따라 이번 검증은 실기기 없이 Android 에뮬레이터에서 수행했다. 통합 브랜치에는 병합하지 않았다.

## 목표와 요구사항

객체 인식·거리 처리·경고의 소프트웨어 동작을 실제 Android 런타임에서 검증한다. 실제 CameraX 프레임, YOLO/FastSAM 네이티브 추론, 권한 상태, 한국어 TTS 콜백을 사용한다. 진단 메시지 수신·APK 컴파일·OS 부팅을 기능 성공으로 세지 않는다. 기존 실패 목록을 보존하고 새 실패를 구분한다. 정상 동작과 취소·재연결·재진입을 함께 확인한다.

물리 거리 ±5%, 실제 조명·각도에 따른 정확도, 휴대전화 발열은 이번 환경에서 검증하지 않는다. ARCore Depth API는 Android 에뮬레이터에서 지원하지 않는다([공식 문서](https://developers.google.com/ar/develop/java/depth/quickstart?hl=ko)). 깊이 미지원 시 정책은 JVM 회귀로 확인하며, 가짜 미터 값을 실제 측정 성공으로 기록하지 않는다.

## 단계별 결과

| 단계 | 수행 내용 | 결과 |
| --- | --- | --- |
| 1 | 전체 Android 빌드·의존성·Release 격리 | Debug·AndroidTest·unsigned Release 조립, Release BuildConfig 격리 통과 |
| 2 | 기존 실패 재분류와 fixture 복구 | strict JVM 13,157개 중 실패 231 → 31, 오류 0, 건너뜀 20. SDK adapter 20개 통과 |
| 3 | 실제 Android 15·16 에뮬레이터 | 아래 실제 결과표 참조. 모든 단계를 실행하며 실패를 숨기지 않음 |
| 4 | 조건부 69개·모델 11개 | 기존 재검토 유지: 코드 확인 4 / 부분 3 / 잔여 62. 모델 검증 전체 완료 아님 |
| 5 | 남은 소프트웨어 결함 추적 | strict 잔여 31개 및 에뮬레이터의 실패·미검증 경로를 별도 유지 |

### 빌드·JVM 근거

- 전체 빌드 소스 `75fd228a94a489ffe4c882e99f4fcb0840742e75`: [run 44002386892](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44002386892). strict 실패 231개는 기준 브랜치와 ID·오류가 동일했다.
- fixture 복구 후 `5891031bdea4c5ad20334cace92e8456ed3c06b6`: [run 44005999333](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44005999333). 13,157개 / 실패 31 / 오류 0 / 건너뜀 20. 기존 실패 200개 해소, 새 실패 ID 0. 이는 시험 도구의 오류 복구이며 제품 결함 200개 수정이라는 뜻이 아니다.
- 공유 fixture가 인터페이스 기본 메서드를 차단하던 Proxy를 실제 기본 동작을 상속하는 어댑터로 교체했다. `publish` reflection의 실제 Boolean 반환형과 새 생성자 인수를 맞추고, 취소 단독 시험에는 기존 미오픈 fixture를 사용했다.
- 잔여 31개는 소스 구조 검사 29개와 안내 동작 회귀 2개다. [현재 실패 CSV](walkmate-vision-ci-remaining-20261117.csv)에 정확한 ID·오류를 기록했다. 두 안내 회귀를 단순 검사 노후화로 단정하지 않는다. 전체 strict CI는 계속 FAIL이다.
- 거리·전경 보존·출처 시계·미터 없는 경고·게시자 회귀 등 관련 suite와 SDK adapter 20개는 통과했다.

### 실제 에뮬레이터 결과

| 환경 | 기능 시험 (AR 진단 제외) | ARCore 세션 생성·지원 조회 | 전체 판정 |
| --- | --- | --- | --- |
| Android 15 / API 35 | 16/17 통과, 1 실패 | 실패 | FAIL |
| Android 16 / API 36 | 10/17 통과, 7 실패 | 실패 | FAIL |

| 실행 단계 | API 35 | API 36 |
| --- | --- | --- |
| camera-layout | 1/1, PASS | 1/1, PASS |
| camera-open-close-reopen | 1/1, PASS | 1/1, PASS |
| native-model-pair | 1/2, FAIL | 1/2, FAIL |
| native-model-admission | 3/3, PASS | 3/3, PASS |
| native-point-tracking | 1/1, PASS | 1/1, PASS |
| arcore-capability-diagnostic | 1/1, FAIL / 세션 관측 실패 | 1/1, FAIL / 세션 관측 실패 |
| permission-granted | 1/1, PASS | 1/1, PASS |
| permission-coarse-only | 1/1, PASS | 1/1, PASS |
| permission-no-location | 1/1, PASS | 1/1, PASS |
| native-speech-continuity | 3/3, PASS | 0/3, FAIL |
| unknown-object-speech | 3/3, PASS | 0/3, FAIL |

카메라 시험은 실제 Main 진입과 제품 CameraX 컨트롤러를 사용한다. 카메라를 두 번 열고 닫으며 실제 YUV→ARGB 복사 프레임을 각 회차 3장 이상 확인하고 종료 상태를 관측한다. 매번 RESUMED 상태를 복구해 시험 자체가 재시작을 차단하지 않게 했다. 첫 화면 캡처는 초기 개인정보 상태 확인 화면이며 홈·로그인 성공 증거가 아니다.

모델 시험은 실제 제품 YOLO/FastSAM CPU 모델 인스턴스를 열고 두 소유자 사이의 전송·재사용을 검사한다. OpenCV 추적과 네이티브 작업 승인·취소도 실제 Android에서 실행한다. 한국어 음성 시험은 실제 TTS START/DONE을 기다린다. Android 15 이상에서 필요한 실제 전면 Activity를 시험에 제공했으며 제품 오디오 정책을 우회하지 않는다([공식 오디오 포커스 규칙](https://developer.android.com/about/versions/15/behavior-changes-15)). eSpeak는 이 시험의 실제 한국어 TTS 엔진이며 Google/Samsung 엔진 결과를 대신하지 않는다.

### 실패를 통해 보정한 검증 환경

- 초기 에뮬레이터는 디스크 부족으로 OS 부팅 전에 종료됐다. 에뮬레이터 전용 VM에서 사용하지 않는 NDK를 SDK manager로 제거하고 sparse checkout·8GiB 가용 공간 검사를 추가했다. 앱 카메라 실패로 분류하지 않았다.
- 최초 Android 15 실행은 JUnit 18/18이었지만 ARCore 시험이 관측 문자열 존재만 검사해 실제 `FatalException`을 숨겼다. 새 runner는 `sessionError=none`과 실제 Boolean 지원 조회가 함께 있어야 AR 단계를 통과시킨다. telemetry `sendStatus(0, ...)`도 완료한 시험으로 세지 않는다.
- 최초 Android 16 실행은 11/18이었다. 네이티브 전송 1개와 System UI ANR 창에 가려진 음성 6개가 실패했다. [원래 실행](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44009525899)은 보존한다. 이를 앱 ANR 또는 최종 통과 결과로 바꾸지 않았다.
- 같은 APK를 유지한 채 공식 에뮬레이터 빌드 `15004761`로 고정하고 CPU 4개·RAM 4GiB·720×1280·Vulkan 비활성 설정으로 재검증했다. 최종 판정은 위 표와 [재실행 원시 결과](walkmate-emulator-review-20261117.json)에 따른다. 모델·STOP 임계값·취소 기한은 완화하지 않았다.

## 재현 정보

- 빌드 소스: `0b20f534608c9f4b5d795cc416c12afab32b7536`, [APK 빌드 run 44009525899](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44009525899), artifact `14296413133`.
- 실제 host runner: `38d1a087dea11c6d48aec2eb5604e5a7518059ff`, [에뮬레이터 run 44013483458](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44013483458). 앱 APK를 재빌드하거나 바꿔 끼우지 않았다.
- Debug APK SHA-256: `5f1036e7feef91d11935cfee244f4ebec6052802caffd7df63d14e51da623b5c`.
- AndroidTest APK SHA-256: `f8170d3011e5c443c78f07b47b32023cc91ae5d870e23231ae30c519eacb2f76`.
- 에뮬레이터: `36.4.10.0 (build_id 15004761)`, Google APIs x86_64, Pixel 6, KVM.
- eSpeak 1.52.0 SHA-256: `741b46abf84d843f9b0cce80136f60ffee9b9fe591601b9701aa2a9ff99c9ddf`.
- 공식 ARCore 에뮬레이터 1.57.0 APK SHA-256: `92741f6f873c232a07173b50adeee6b1c2f5a048bc071c80cf741b0cde0f73c4`.

### API 35

- 실제 OS: `google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`
- 앱 APK / AndroidTest SHA-256은 아래 공통 값과 동일하다.
- ARCore 관측: `{"availability": "SUPPORTED_INSTALLED", "declaredDepthFeature": "false", "automaticDepthSupported": "null", "rawDepthOnlySupported": "null", "sessionError": "FatalException"}`
- [작업 로그](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44013483458/job/133805751582) / 증거 artifact `14297099779`.

### API 36

- 실제 OS: `google/sdk_gphone64_x86_64/emu64xa:16/BE2A.250530.026.F3/13894323:userdebug/dev-keys`
- 앱 APK / AndroidTest SHA-256은 아래 공통 값과 동일하다.
- ARCore 관측: `{"availability": "SUPPORTED_INSTALLED", "declaredDepthFeature": "false", "automaticDepthSupported": "null", "rawDepthOnlySupported": "null", "sessionError": "FatalException"}`
- [작업 로그](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44013483458/job/133805750883) / 증거 artifact `14297888424`.


## 남은 실패와 다음 작업

최종 실행에서 Android 15는 기능 16/17, Android 16은 10/17이 통과했다. 기능 17개는 ARCore 진단 1개를 제외한 수치다. 원래 JUnit 합계는 각각 17/18, 11/18이지만 진단 JUnit의 성공은 ARCore 세션 성공을 뜻하지 않아 전체 판정은 모두 FAIL이다.

전환 후 FastSAM 호출은 두 OS 모두 `vision_invoke_failed`로 실패했다. 앞선 Android 15 실행에서는 통과했으므로 재현성이 확보되지 않았다. 원인을 CPU 성능으로 단정하지 않는다. Android 16의 음성 6개는 최종 화면에서도 System UI 응답 없음 창이 확인됐고 실제 foreground host 확보에 실패했다. 버전·자원 변경으로 해결되지 않았다.

ARCore는 `SUPPORTED_INSTALLED`였으나 `Session` 생성에서 `FatalException`이 발생했다. logcat은 카메라 ID `0`의 characteristics 조회 실패를 기록한다. 깊이 지원 조회의 `null`을 정상적인 `false` 미지원 관측으로 바꿔 해석하지 않는다.

우선 전환 후 FastSAM 호출 실패의 cause chain·네이티브 종료 기록을 확보하고, Android 16 System UI ANR 차단과 ARCore 카메라 ID 호환성을 분리 재현한다. 생산 코드의 기한을 늘리거나 실패 검사를 건너뛰어 통과시키지 않는다.

1. 잔여 안내 회귀 2개는 시간 경계에서 미완료 ACTION이 남는 조건과 자동 도착 조건을 실제 상태 전이로 분석한다. 시험의 기대값부터 낮추지 않는다. 소스 구조 검사 29개는 현재 구조와 요구 동작을 항목별 대조한다.
2. 조건부 69개는 기존 표를 기준으로 해당되는 재현을 추가한다. 실제 Android에서 실행한 항목만 새 증거로 연결하며 69개 전체를 해결 처리하지 않는다.
3. 모델 11개는 기존 실제 YOLO 170회·FastSAM 20회 평가와 미달 사례를 유지한다. 에뮬레이터 네이티브 추론 통과는 전체 precision/mAP 개선 증거가 아니다.
4. 로그인·전체 보행 UI, AR 프레임 획득, 제조사 TTS·Android GPU, 실제 거리 ±5%·발열은 미검증이다. 현재 범위는 에뮬레이터 검증으로 유지하며 휴대전화 테스트를 사용자에게 즉시 요구하지 않는다.

이번 반영은 검증 코드·CI·fixture·문서 변경이다. 제품 `main`/`debug` 코드·모델·리소스·Gradle은 빌드 검증한 `75fd228a`와 동일하다. 최종 문서 집계 커밋 자체의 전체 CI 성공으로 위 여러 소스 커밋의 결과를 바꿔 표기하지 않는다.
