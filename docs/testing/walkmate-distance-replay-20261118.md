# WalkMate 거리·경고 재현 및 Android 후속 검증

검증일은 2026-11-18 한국 시간이다. PR #4의 `c080805e0db223366698204ab601e1549264bdab`에서 시작했다. 목표는 앱이 유효한 거리와 경고를 제공하고, 입력이 끊겼을 때 오래된 거리를 숨긴 뒤 새 관측으로 복구하는지 확인하는 것이다. Android 15·16 에뮬레이터와 합성 깊이값을 사용했다. [PR #4](https://github.com/ddobagih/Hanium_Dreamup/pull/4)

## 1–2. 거리와 경고

| 같은 앱 경로에 넣은 장면 | 관측한 결과 |
| --- | --- |
| 하나의 장애물이 2.50 → 2.00 → 1.50 → 1.00m로 접근 | 같은 추적 ID로 거리 표시에 반영했고, 근접 시 경고가 선택됐다. |
| 가까운 0.80m Raw 전경과 먼 2.20m Full 자료 | 모호한 전경에서 수치가 표시되지 않았다. 전경 없는 대조군에서는 2.20m가 표시됐다. |
| 1.60m 이후 깊이 입력 소실과 시각적 접근, 이후 1.30m 재입력 | 누락 중 수치·걸음 수를 숨기고 근거가 있는 주의 경고를 선택했다. 만료한 관측은 발화 후보에서 제거됐고 새 입력은 1.30m로 표시됐다. |

현재 프레임 추적 관측 → 거리 계산 → 인식 라벨 → 발화 정책을 제품 코드로 실행했다. 위치 좌표와 깊이 배열을 재현한 경계는 테스트 입력이다. 소리 재생과 CameraX 실제 프레임은 별도 Android 검사에서 확인했다. 세 장면은 로컬 JVM 3/3, Android 15 3/3, Android 16 3/3이다. 제품의 거리·경고 문턱은 이 사례들의 통과 결과를 기준으로 유지했다.

## 3. 회귀와 항목 검토

전체 Gradle의 Debug·AndroidTest·unsigned Release 조립과 Release BuildConfig 격리가 통과했다. `6ef93977f2cf5e0c29af0c2964b17b61527ed525` strict JVM은 13,157개 중 실패 30개, 오류 0개, 건너뜀 20개다. 이전 31개 대비 새 실패 ID는 0개다. SDK adapter 20개와 분리 실행한 업로드 취소 1개도 통과했다. [전체 빌드와 테스트](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44258747954)

- 방향 안내 경계 시험은 120초 종료를 가로지른 마지막 음성에도 정상 START/DONE 수명을 부여했다. 120초 관측, 두 방향 경계, 안내 선점 금지, 최종 완료와 GPS/권한 조건을 확인했다.
- 자동 도착 회귀의 첫 실패 입력에서 raw 위치는 목적지 좌표에 도달했고 보고 오차는 8m였다. 직선 경로의 끝에 보호되어야 하는 우회전 안내가 fixture에 들어 있었다. 직선 도착에는 목적지 안내를 사용하고, 목적지 접근 주의 문구와 실제 도착·종료를 구분하도록 fixture를 고쳤다. 캐시 사용 재시도는 Gradle 의존성 4개 검증 오류로 시험 전에 종료됐다. 의존성 검증을 유지한 빈 캐시 실행 `4bffdd22d07a6e4e5da9a7cda94931ecb218407c`에서 자동 도착을 포함한 방향 경계 11개·콜드 스타트 5개·일반 안내 2개, 총 18개 모두 통과했다. 전체 13,157개 집계는 앞의 전체 실행 결과다. [도착 데이터 첫 재현](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44261886904) · [최종 재검증](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44264275676)
- 이전 실패 ID 29개는 소스 문자열·구조 검사다. 카메라·깊이·모델에 직접 닿는 10개를 먼저 대조했다. 카메라 프레임 복사 후 닫기와 ARCore 지원 조회 후 세션 close는 현재 코드에서 확인했으며, 관련 기기 연결과 재시도 동작은 케이스별 실제 검증을 이어간다.
- 조건부 69개를 영향과 입력 종류로 검토했다. 우선 재현 15개, 관련 경계 36개, 카메라·환경 의존 9개, 비용 계측 5개, 기존 보완 확인 4개다. 보완 확인 4 / 부분 보완 3 / 잔여 62라는 분류는 유지한다. [69개 항목과 우선순위](../planning/walkmate-vision-followup-review-20261116.md)

## 모델 조건 비교

현재 앱과 같은 YOLO 모델을 Linux LiteRT CPU에서 사진 24장에 4조건으로 총 96회 실행했다. 원본 양성 표본은 사진 21장·부분 주석 41개이고, 별도 배경 표본은 3장이다. 클래스와 박스 IoU 0.5 이상에서 정답에 일대일로 대응시켰다. 회전에는 정답 박스도 같은 변환을 적용했다.

| 입력 | 정답이 맞은 양성 사진 | 목표 일치 | 원본에서 사라진 일치 / 새 일치 | 배경 채택 |
| --- | ---: | ---: | ---: | ---: |
| 원본 | 16/21 | 26/41 | 0 / 0 | 0 |
| RGB 밝기 45% | 16/21 | 26/41 | 1 / 1 | 0 |
| 영상 평면 10° 회전 | 16/21 | 26/41 | 2 / 2 | 1 |
| 밝기 45%와 10° 회전 | 14/21 | 22/41 | 5 / 1 | 0 |

밝기만 바꾸거나 기울기만 바꿨을 때 총 일치 수는 같지만 일부 객체가 바뀌었다. 두 조건을 합치면 일치 5개가 빠지고 1개가 추가됐다. 기울기만 준 조건에서 배경 3장 중 1장에 탐지가 1건 생겼다. 밝기와 기울기가 함께 나쁜 상황과 배경 오탐을 우선 재검증 대상으로 본다.

기존 COCO 선택 표본에서 소형 undefined/49, 중형 undefined/27, 대형 undefined/34가 일치했다. 소형 보행자는 6/31였다. 이 표본의 픽셀 크기는 실제 촬영 거리를 보증하지 않는다. 이번 밝기·회전 결과는 합성 영상 변화에 대한 결과이며 물리적 조명·시점·거리, 전체 mAP는 미검증이다. 사용자 원본 11개 과제에는 [기존 모델별 근거](walkmate-vision-model-review-20261116.md)와 함께 사용한다.

- [96회 추론 실행](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44260056004) · [이미지별 결과와 해시](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44260056004/artifacts/14406794543)
- 모델 SHA-256 `41ec417342f6aea7f4735de009e257ffe92071a055647b9a981f451089d3e79c`, 설정 SHA-256 `baf27679af9ff6549140b716230bf2ec9086ced8eba97ed5490e42294cdb5686`, 실험 소스 `02808267db4c517975d6f39d8475a7d1d1c85239`.


## 4. Android 15·16 실행

| 검사 | Android 15 | Android 16 |
| --- | --- | --- |
| 거리·경고 재현 | 3/3 | 3/3 |
| 카메라 배치 | 1/1 | 1/1 |
| CameraX 열기·종료·재연결 | 1/1 | 1/1 |
| YOLO·FastSAM 모델 전환 | 2/2 | 2/2 |
| 네이티브 모델 승인 | 3/3 | 3/3 |
| OpenCV 포인트 추적 | 0/1 | 1/1 |
| OS 권한 부여 | 1/1 | 1/1 |
| 대략 위치 권한 | 1/1 | 1/1 |
| 위치 권한 없음 | 1/1 | 1/1 |
| 실제 TTS 콜백 | 3/3 | 3/3 |
| 미학습 장애물 음성 | 3/3 | 3/3 |
| ARCore 세션 생성·지원 조회 | 실패 · `FatalException` | 실패 · `FatalException` |

ARCore 진단을 뺀 기능은 Android 15 19/20, Android 16 20/20다. 최초 동일 APK 재실행에서는 Android 16의 음성 6개가 System UI 응답 없음 창에 가려졌다. 별도 재부팅 실행은 해당 창 감지가 없고 아무 조치도 작동하지 않은 상태에서 음성 6개를 통과했다. 새 APK 실행에서는 두 버전 모두 음성 6개가 통과했다. 앞서 실패한 FastSAM 전환도 이번 실행에서는 각 2/2를 통과했다. 과거 실패와 반복 성공을 함께 기록한다. [이전 APK 테스트 순서 비교](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44257076691) · [Android 16 재부팅 후 재현](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44260289417)

Android 15 포인트 추적의 실패는 `Functional fixture deadline at 250`이다. 같은 케이스가 이전 Android 15와 이번 Android 16에서 통과했고 별도 Android 16 재실행에서도 실패했다. 제품이나 시험의 제한 시간을 바꾸지 않았다 (`private const val FUNCTIONAL_BUDGET_NS = 100_000_000L`). 원인은 미확정이다.

두 버전 모두 CameraX를 두 번 열고 두 번 닫았다. 실제로 복사한 프레임은 Android 15 7장, Android 16 6장이다. ARCore는 `SUPPORTED_INSTALLED` 상태에서 `FatalException`으로 세션 생성과 깊이 지원 조회에 실패했다. 별도 AR 단계의 실패로 집계했다. [Android 15 로그](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44258747954/job/134655753455) · [Android 16 로그](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44258747954/job/134655753342)

## 5. 결과와 남은 검증

- 실측 거리 오차 ±5% 달성 여부, 실제 조명·시점에 따른 성능과 발열은 미검증이다. 합성 입력에서의 거리 비교는 앱 로직 검증이다. [ARCore Depth 에뮬레이터 지원 안내](https://developers.google.com/ar/develop/java/depth/quickstart)
- 통합 테스트 실패는 위 결과대로 유지한다. 다음 재현 우선순위는 포인트 추적 시간 제한의 실제 대상 처리량·스케줄링 비교와 ARCore 세션 실패다. 거리·경고 우선순위는 69개 후속 표에서 확인한다.
- 실제 검증 소스는 `6ef93977f2cf5e0c29af0c2964b17b61527ed525`이고 화면·로그는 [Android 15 증거](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44258747954/artifacts/14409156135), [Android 16 증거](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/44258747954/artifacts/14408467331)에 있다. PR 기록에는 이 시험 파일들과 별도 모델 실행 파일을 반영했다.
