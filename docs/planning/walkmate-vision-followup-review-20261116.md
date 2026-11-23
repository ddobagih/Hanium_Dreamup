# 객체 인식·거리 측정 후속 검토

2026-11-21의 [녹화 자료 비교](../testing/walkmate-recorded-validation-20261121.md)에서 이어서 실제 연속 보행·거리 화면·한국어 음성을 대조했다. [2026-11-22 보행 검증](../testing/walkmate-walking-validation-20261122.md) · [조건부 개선 69개와 모델·검증 11개 개별 판정](../testing/walkmate-followup-decisions-20261122.md)

## 2026-11-18 조건부 69개 검증 우선순위

코드 보완 확인 4개, 부분 보완 3개, 잔여 조건·추가 재현 62개를 기존 판정으로 사용한다. 다음 표는 제품 영향과 필요한 입력으로 검증 순서를 정한 것이다.

| 우선 검토 범위 | 개수 | ID | 관측 기준 |
| --- | ---: | --- | --- |
| 거리·경고 또는 인식 복구부터 재현 | 15 | 03·10·14·53·59·62·64·68·73·96·97·107·110·113·116 | 실제 영향이 큰 거리 오류, 경고 누락·과잉, 인식 복구 실패부터 재현한다. 10번은 근접 Raw 전경이 있는 합성 장면에서 먼 Full 거리가 표시되지 않음을 확인했다. 분할 없는 bbox의 표면 소속 문제는 부분 보완 상태를 유지한다. |
| 관련 회귀를 추가로 확인 | 36 | 11·16·18·20·25·28·29·30·31·32·34·40·44·45·46·54·55·57·63·66·72·74·75·77·80·84·85·86·87·89·101·102·109·111·114·120 | 노이즈·추적·분할·부분 측정·안내 제한의 경계 사례다. 정상 동작이 차단되는지와 보호 규칙을 완화했을 때의 부작용을 같은 입력에서 비교한다. |
| 카메라 입력·현장 조건 확인 | 9 | 09·22·48·50·52·61·82·83·88 | 조명·가림, 센서 자세·시계, 기기 장착과 YUV 메타데이터가 필요한 사례다. 합성·에뮬레이터에서 확인한 범위와 실제 카메라 입력이 필요한 범위를 표시한다. |
| 지연·메모리 계측 후 판단 | 5 | 17·69·70·71·91 | 기존 처리량·프레임 지연·복사 비용을 측정한 뒤 구조 수정의 이득과 증거 소실 여부를 비교한다. |
| 기존 코드 보완의 회귀 확인 | 4 | 33·67·100·126 | 33·67·100·126은 이전 제품 코드 개선과 관련 회귀 결과가 있는 항목이다. 제한 조건은 아래 기존 표를 따른다. |

[거리·경고 재현 결과와 Android 검증](../testing/walkmate-distance-replay-20261118.md)을 확인한다.

## 2026-11-17 현재 검증 방식과 결과

사용자 요청에 따라 실기기 없이 Android 15·16 에뮬레이터에서 검증을 진행했다. [현재 검증 보고서](../testing/walkmate-emulator-review-20261117.md)가 최신 실행 상태다. 아래 2026-11-16 정적 재검토와 조건부 69개 분류는 당시 근거로 보존한다.

- Debug·AndroidTest·unsigned Release 조립과 Release BuildConfig 격리 통과.
- 잘못된 테스트 fixture 복구 후 strict JVM 13,157개 / 실패 31 / 오류 0 / 건너뜀 20. 기존 실패 200개 해소, 새 실패 ID 0. SDK adapter 20개 통과. 전체 CI는 FAIL이다.
- 실제 에뮬레이터 최종 실행: Android 15 기능 16/17, Android 16 기능 10/17 통과. 카메라 두 차례 열기·실제 프레임 복사·두 차례 종료는 모두 통과했다.
- FastSAM 전환 후 호출 실패는 두 OS에 남았다. Android 16 음성 6개는 System UI ANR 창에 막혔다. ARCore 세션 생성도 두 OS 모두 실패했다. 진단 JUnit 성공을 세션 성공으로 집계하지 않는다.
- 다음 우선순위는 FastSAM 실패 원인·ARCore 카메라 호환성·Android 16 검증 환경 분리 재현과 남은 안내 회귀 2개 분석이다. 실측 거리 ±5%·발열·전체 로그인/보행 UI는 미검증으로 유지하며 현재 진행을 휴대전화 보유 여부로 막지 않는다.

---

검토 기준: 2026-11-16. 원본 검토는 보존하고, 마지막 전체 검증 head는 `fc6677f9e925c28ef9b6e4f6014a063407e9f4e2`다.
원본 127개 재분류는 보존한다. 아래는 수정 후 코드 조건의 정적 대조이며, 실기기·현장 성능 또는 69개 해결 완료를 뜻하지 않는다.

## 조건부 개선 69개

| 후속 상태 | 개수 | 의미 |
| --- | ---: | --- |
| 코드 보완 확인 | 4 | 33·67·100·126. 실제 정책·전체 회귀에서 확인한 코드 범위 |
| 부분 보완 | 3 | 10·28·55. 관련 수정은 있으나 원래 문제의 나머지 조건이 존재 |
| 잔여 조건·추가 재현 | 62 | 조건이 남거나 최종 영향 재현이 필요. 모두 즉시 결함으로 확정하지 않음 |

33번의 전역 안내 간격과 객체 소속 모호성 방어는 유지된다. 126번은 실행 전 예약 갱신이며 이미 시작한 발화의 무제한 선점을 추가하지 않는다.
이 표의 모든 행마다 새 검사를 실행한 것은 아니다. 전체 실패를 기준 브랜치와 비교하고 관련 회귀를 보정한 뒤, `fc6677f9`의 전체 strict JVM 13,157개에서 기준과 같은 실패 231개·건너뜀 20개만 남았다. 추가 실패는 0개이며 SDK adapter 20개는 통과했다. 별도 심화 검토의 얇은 X/Y 전경 부작용 2개는 수정 전 실패·수정 후 실제 Java 19개 통과를 확인했다. 마지막 Android 통합에서도 전경 suite 15개·별도 깊이 장면 4개가 통과했다. 69개 해결 완료·전체 CI PASS로 표시하지 않는다.

| ID | 항목 | 후속 상태 | 수정 후 확인과 남은 범위 | 확인 코드 |
| --- | --- | --- | --- | --- |
| 03 | 경고 발화 중 새 프레임이 오면 거리 문장이 탈락 | 잔여 조건·추가 재현 | 발화 직전 현재 거리·소유권을 재검사한다. 정상 연속 프레임에서의 취소율은 실제 TTS 결합 재현이 필요하다. | [ObstacleDistanceBriefing.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/ObstacleDistanceBriefing.kt) |
| 09 | 흐림·부분 가림을 품질 통과 상태에서 놓침 | 잔여 조건·추가 재현 | crop 밝기는 수정됐지만 흐림 지표·occludedFraction 측정은 추가되지 않았다. | [AndroidOfficialEnvironmentPreflightSources.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/device/environment/AndroidOfficialEnvironmentPreflightSources.kt) |
| 10 | 객체 박스 안의 배경을 객체 표면으로 선택 | 부분 보완 | 지지되는 근접 전경의 배경 대체는 방어하지만, 분할 없는 bbox의 표면 소속 문제는 남는다. | [MaskPolygonExtractor.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/MaskPolygonExtractor.kt) |
| 11 | 작고 가는 물체에 유효한 픽셀이 있어도 거리 없음 | 잔여 조건·추가 재현 | Raw/Full 최소 표본 하한은 유지된다. 얇은 물체에 대한 별도 가용성 평가는 남는다. | [DepthEstimator.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/DepthEstimator.kt) |
| 14 | 통로 옆의 정지 물체에도 정지 단계가 가능 | 잔여 조건·추가 재현 | 단계별 해제 여유는 고쳤지만 STOP의 통로 겹침 필수 조건은 추가하지 않았다. | [MessagePolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/MessagePolicy.kt) |
| 16 | 갱신되지 않은 네 번째 객체가 다른 객체의 3D 추적점도 제거 | 잔여 조건·추가 재현 | 현재 위치가 확인되지 않은 동료를 포함한 대표점 소유권 검사는 유지된다. | [InterFrameDetectionTracker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/InterFrameDetectionTracker.kt) |
| 17 | 프레임 시간 예산 초과가 완료한 객체에도 전파 | 잔여 조건·추가 재현 | 불완전한 배치의 예산 실패가 완료 객체 출력에도 적용되는 분기는 유지된다. | [InterFrameDetectionTracker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/InterFrameDetectionTracker.kt) |
| 18 | 서로 다른 객체가 겹칠 때 둘 다 추적 중단 | 잔여 조건·추가 재현 | 겹치는 경쟁 객체의 추적 거절은 유지된다. ID 혼동 방어를 빼지 않고 복구를 재현해야 한다. | [InterFrameDetectionTracker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/InterFrameDetectionTracker.kt) |
| 20 | 음성의 표면 표본은 거리가 비슷하면 공간상 떨어져도 묶임 | 잔여 조건·추가 재현 | 최근접 일관 거리는 값의 밀집도로 고른다. 표본의 공간 연결성은 별도 증명이 필요하다. | [MeasuredSurfaceRange.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/MeasuredSurfaceRange.kt) |
| 22 | 앵커에서 8m를 넘는 순간 표면 거리 공백 | 잔여 조건·추가 재현 | 앵커 상대 위치 제곱합 64 초과 시 자세를 비우는 분기는 유지된다. | [ArCoreFrameProvider.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/ArCoreFrameProvider.kt) |
| 25 | 부분 crop 입력이면 미학습 객체 분석을 건너뜀 | 잔여 조건·추가 재현 | 미학습 실시간 경로의 전체 crop 요구는 유지된다. 일반 crop 거절만 제거하지 않는다. | [UnknownCaptureCoordinator.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/unknown/UnknownCaptureCoordinator.kt) |
| 28 | 부분 표면 경고에 적어도 3회·700ms 필요 | 부분 보완 | Raw/Full 교대 확인은 보완됐지만 부분 근접 영역의 3회·700ms 조건은 유지된다. | [UnknownObjectDepthPipeline.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownObjectDepthPipeline.kt) |
| 29 | 마스크 한 픽셀이 박스 밖이면 경계면 연결 탈락 | 잔여 조건·추가 재현 | 점자 마스크의 모든 픽셀 포함 요구는 유지된다. | [TactileSemanticMaskSelector.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/TactileSemanticMaskSelector.kt) |
| 30 | 인접 점자블록 상자가 조금만 겹쳐도 둘 다 모호 처리 | 잔여 조건·추가 재현 | 다른 유효 점자 검출 bbox와의 겹침을 모호성으로 처리하는 조건은 유지된다. | [TactileSemanticMaskSelector.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/TactileSemanticMaskSelector.kt) |
| 31 | 상자 안의 작은 다른 표면이 유일한 마스크로 연결 가능 | 잔여 조건·추가 재현 | 유일한 내부 마스크는 기하 후보다. 작은 다른 표면이 최종 깊이·안내까지 승인되는지 추가 재현이 필요하다. | [TactileSemanticMaskSelector.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/TactileSemanticMaskSelector.kt) |
| 32 | 작거나 잠깐 보이는 객체는 감지돼도 보조 안내 없음 | 잔여 조건·추가 재현 | 면적·점수·반복 조건은 유지된다. 실제 가까운 작은 객체의 누락과 오탐을 함께 측정해야 한다. | [AndroidNonMetricObstacleAdvisoryPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/AndroidNonMetricObstacleAdvisoryPolicy.kt) |
| 33 | 같은 방향의 다른 사람이 앞사람의 8초 제한을 공유 | 코드 보완 확인 | 동일 종류·구역도 상호 유일 IoU 연결의 관측 ID별 간격을 쓴다. 같은 구역의 두 객체 회귀가 통과했다. 전역 간격은 남는다. | [AndroidNonMetricObstacleAdvisoryPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/AndroidNonMetricObstacleAdvisoryPolicy.kt) |
| 34 | 대기열이 차면 나중에 나타난 중앙 장애물을 즉시 넣지 못함 | 잔여 조건·추가 재현 | 보조 안내 큐의 제한·FIFO는 유지된다. 현재 중앙 후보의 우선 교체는 추가하지 않았다. | [AndroidNonMetricObstacleAdvisoryPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/AndroidNonMetricObstacleAdvisoryPolicy.kt) |
| 40 | 추적 불가 시 과거 객체 상자가 현재 영상의 다른 위치에 표시될 수 있음 | 잔여 조건·추가 재현 | 현재 추적 좌표가 없을 때 과거 검출 상자를 쓰는 표시 경로는 별도 검증이 필요하다. | [FrameSynthesisController.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/frame/FrameSynthesisController.kt) |
| 44 | 같은 표면에서 유효한 깊이 픽셀만 옮겨도 거리 이력을 비움 | 잔여 조건·추가 재현 | 대표 지지 마스크 IoU 0.80과 calibration 배열 일치 요구는 유지된다. | [UnknownObjectDepthPipeline.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownObjectDepthPipeline.kt) |
| 45 | 길어도 폭 2픽셀인 마스크는 내부 깊이 표본이 모두 사라짐 | 잔여 조건·추가 재현 | 경계 침식은 유지된다. 2px 영역을 정밀 거리로 일괄 승인하지 않는다. | [MaskDepthEstimator.java](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/MaskDepthEstimator.java) |
| 46 | 여러 조각인 마스크의 위험 거리 계산에서 가까운 표본을 잃음 | 잔여 조건·추가 재현 | 여러 구성 영역의 통계 전달은 그대로다. 전체 거리와 부분 근접 거리의 경고 경계를 비교해야 한다. | [UnknownObjectDepthPipeline.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownObjectDepthPipeline.kt) |
| 48 | 휴대폰을 옆으로 돌리면 실제 정면 장애물을 통로 밖으로 제외 | 잔여 조건·추가 재현 | 카메라 정면 근사도 강한 통로 밖 제외에 쓰일 수 있다. 실제 보행 방향과 다른 휴대 방향 재현이 필요하다. | [UnknownSpatialRelevance.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownSpatialRelevance.kt) |
| 50 | 카메라가 지상 1.10m 미만이면 같은 평평한 바닥이 장애물로 바뀜 | 잔여 조건·추가 재현 | 바닥의 카메라 높이 1.1~2.2m 가정은 유지된다. 평면 수집 순서 수정은 이 높이 가정을 바꾸지 않는다. | [UnknownSpatialRelevance.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownSpatialRelevance.kt) |
| 52 | 통로 위를 가로지르는 높은 표면도 보행 장애물로 분류 | 잔여 조건·추가 재현 | 통로 포함에는 인체 높이·통과 여유의 별도 상한이 없다. 실제 정지 안내까지 연결해 확인해야 한다. | [UnknownSpatialRelevance.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownSpatialRelevance.kt) |
| 53 | 통로 내 장애물의 거리로 통로 밖 가장자리의 거리값을 채택 | 잔여 조건·추가 재현 | 최근접 거리 선택은 전체 유효 표면에서 이뤄진다. 통로 침범 부분의 거리와 구분하는 과제는 남는다. | [UnknownSpatialRelevance.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownSpatialRelevance.kt) |
| 54 | 한 프레임에서 한 사람에 사람 상자 두 개가 동시에 나옴 | 잔여 조건·추가 재현 | end-to-end 파서는 추가 NMS 없이 모델의 억제를 전제한다. 동일 사람 중복과 겹친 두 사람을 구분해 평가해야 한다. | [YoloEndToEndOutputParser.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/YoloEndToEndOutputParser.kt) |
| 55 | 한 프레임의 같은 위치에 서로 다른 차량 이름이 동시에 채택됨 | 부분 보완 | 같은 박스의 호환 차량 이름은 화면 표시에서 통합된다. 파서의 중복 채택까지 해결된 것은 아니다. | [RecognitionDisplayPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/frame/RecognitionDisplayPolicy.kt) |
| 57 | 서로 거의 겹치지 않는 표면 마스크를 상자만 보고 하나 제거 | 잔여 조건·추가 재현 | 유효한 상위 마스크를 채택한 뒤의 bbox NMS는 유지된다. 서로 다른 마스크 소거 가능성은 남는다. | [FastSamDecoder.java](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/unknown/segmentation/FastSamDecoder.java) |
| 59 | AR 위치 추적이 일시 정지되면 새 영상이 있어도 기본 YOLO 제출을 중단 | 잔여 조건·추가 재현 | 비추적 RGB 복사는 가능해도 timestamp=null과 깊이 일치 admission 때문에 기본 제출은 거절된다. | [ArFrameRecognitionCapture.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/frame/ArFrameRecognitionCapture.kt) |
| 61 | 카메라 분석 콜백 전의 대기 시간은 객체 신선도에서 빠짐 | 잔여 조건·추가 재현 | 콜백 시작 시각 사용은 남는다. CameraX 1.6.1·Camera2의 REALTIME/UNKNOWN 시계 출처를 확인하고 실제 큐 지연·재시작/휴면 전후를 계측할 조건을 정리했다. 원시 시각을 elapsed로 일괄 치환하지 않았다. | [PrimaryCameraFallbackDetectorWorker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/primary/PrimaryCameraFallbackDetectorWorker.kt) |
| 62 | 분석기 종료가 한 번 2초를 넘으면 같은 카메라 제어기로 인식 재시작 불가 | 잔여 조건·추가 재현 | releaseBlocked 상태는 여전히 시작을 막는다. 작업 배출 확인 없는 강제 해제는 추가하지 않았다. | [CameraFallbackController.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/camera/CameraFallbackController.kt) |
| 63 | 새 객체는 긴급 정지 예외의 100ms 시점에 필요한 접근 시간을 만들 수 없음 | 잔여 조건·추가 재현 | 100ms 예외에도 독립 접근 시간·Raw 신뢰도·2회 근거가 필요하다. 새 객체 즉시 STOP 경로가 아니다. | [WalkSafeFeedbackPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/WalkSafeFeedbackPolicy.kt) |
| 64 | 다른 장애물이 훨씬 급해져도 같은 정지 단계의 기존 안내를 선점할 수 없음 | 잔여 조건·추가 재현 | 같은 단계 발화 선점의 대상 제한은 유지된다. 다른 급박한 객체에 대한 제한 선점은 별도 설계 대상이다. | [WalkSafeFeedbackPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/WalkSafeFeedbackPolicy.kt) |
| 66 | 가깝게 겹친 서로 다른 YOLO·FastSAM 객체를 한 경고로 합칠 수 있음 | 잔여 조건·추가 재현 | 모델 간 중복 경고 병합은 같은 캡처의 1대1 근거를 전제로 한다. 다른 표면의 근접 겹침은 결합 재현이 필요하다. | [RiskFeedbackDeliveryController.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/delivery/RiskFeedbackDeliveryController.kt) |
| 67 | 점자블록 비동기 처리 완료가 별도로 유효한 미학습 경고를 취소할 수 있음 | 코드 보완 확인 | 같은 walk·원래 기한의 독립 배치를 한 번 읽어 공유 게이트와 실제 전달에 함께 사용한다. 새 양성·만료/미래 완료/다른 walk·기기 불허 대조와 기존 수명 검사 총 12개가 전체 CI에서 통과했다. | [CompletedTactileCapturePublisher.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/capture/CompletedTactileCapturePublisher.kt) |
| 68 | 제한 시간 안에 끝난 미학습 검출도 경고 평가를 한 번도 받지 못할 수 있음 | 잔여 조건·추가 재현 | 완료 결과는 저장 후 다음 소비 시점에 쓰인다. 캡처 원래 만료 시각은 늘리지 않았다. | [UnknownCaptureCoordinator.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/unknown/UnknownCaptureCoordinator.kt) |
| 69 | 기본 추론을 건너뛸 AR 영상도 추론 일정 검사 전에 YUV 전체를 복사 | 잔여 조건·추가 재현 | AR 입력의 YUV 소유 복사는 기본 추론 일정 승인보다 앞선다. 실제 복사 비용은 미측정이다. | [ArFrameRecognitionCapture.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/frame/ArFrameRecognitionCapture.kt) |
| 70 | 신고 이미지 수집에 동의하면 기본 객체 추론 전 동기 JPEG 인코딩을 수행 | 잔여 조건·추가 재현 | 신고 동의가 있으면 encodeReport가 기본 추론 전에 동기로 호출된다. | [PrimaryArDetectorWorker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/primary/PrimaryArDetectorWorker.kt) |
| 71 | 미학습 깊이 입력에서 같은 세 깊이 배열을 두 번 복사 | 잔여 조건·추가 재현 | freeze의 배열 복사와 Java DepthFrame의 방어 복사는 유지된다. 소유권 없는 공유는 도입하지 않았다. | [FrozenUnknownDepthCapture.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/FrozenUnknownDepthCapture.kt) |
| 72 | 올바르게 검출한 작은 객체도 첫 추적에 필요한 특징점을 확보하지 못함 | 잔여 조건·추가 재현 | 특징점 수·품질 하한은 유지된다. 작은 객체의 재검출과 축소 해상도 실험은 남는다. | [OpenCvPyramidalMotionEstimator.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/OpenCvPyramidalMotionEstimator.kt) |
| 73 | 깊이 표본 사이에 들어간 0.7m 장애물을 2.0m로 확정 | 잔여 조건·추가 재현 | 표본 수 상한과 고정 위치 표본화는 유지된다. 표본 사이의 얇은 전경은 1단계 전경 방어만으로 검출되지 않는다. | [DepthSampler.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/DepthSampler.kt) |
| 74 | 깊이 이상점 두 개가 떨어져 있어도 이웃 전경으로 처리 | 잔여 조건·추가 재현 | 근접 지지의 이웃은 표본 격자 인접성이다. 실제 영상의 연속 픽셀 지지와는 다르다. | [DepthSampler.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/DepthSampler.kt) |
| 75 | 대각선에 몰린 깊이점이 객체 전체를 지지하는 것으로 평가됨 | 잔여 조건·추가 재현 | spatialCoverage는 축 구간 점유율이다. 2D 면적 전체를 관측한 증거로 확장하지 않는다. | [DepthSampler.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/DepthSampler.kt) |
| 77 | 접촉점 깊이 25개 중 이상점 하나로 해당 지점의 거리 확인 실패 | 잔여 조건·추가 재현 | 접촉 5×5 지지의 최대·최소 spread 검사와 중심 픽셀 보존은 유지된다. | [DepthSampler.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/DepthSampler.kt) |
| 80 | 멀리 떨어진 마스크 픽셀 하나가 1m 물체 전체를 부분 측정으로 낮춤 | 잔여 조건·추가 재현 | 고립 미확인 조각 때문에 전체 측정이 PARTIAL이 될 수 있다. 주 구성 영역의 부분 근접 경로와 구분해야 한다. | [MaskDepthEstimator.java](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/MaskDepthEstimator.java) |
| 82 | 직각으로 방향을 바꾼 직후에는 과거 진행 방향이 현재 정면 장애물을 제외 | 잔여 조건·추가 재현 | 이동 방향은 최대 8개·1.5초 이력으로 추정한다. 급회전 직후 강한 제외를 제한하는 변경은 아직 없다. | [CapturedUnknownSpatialSupport.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/CapturedUnknownSpatialSupport.kt) |
| 83 | 완만한 경사 바닥이 1% 기울기에서 통로 장애물로 바뀜 | 잔여 조건·추가 재현 | 평면 높이 차이 1.5cm·바닥 잔차 1.2cm 요구는 유지된다. 경사와 돌출물의 실측 비교가 남는다. | [UnknownSpatialRelevance.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownSpatialRelevance.kt) |
| 84 | 같은 표면의 두 마스크가 RGB·깊이 해상도 비율에 따라 중복 후보로 남음 | 잔여 조건·추가 재현 | 같은 표면 병합의 영상 간격 4px와 품질 0.75 요구는 유지된다. | [UnknownSurfaceGrouping.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownSurfaceGrouping.kt) |
| 85 | 같은 표면의 대표 추적 ID가 거리값 2cm 흔들림으로 교체됨 | 잔여 조건·추가 재현 | 대표는 단계·TTC·거리 순으로 매번 선택한다. 작은 거리 교대 시 대표 ID 연속성은 별도 과제다. | [UnknownSurfaceGrouping.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownSurfaceGrouping.kt) |
| 86 | 올바른 검출도 추적 특징점 대부분을 실제 물체 밖에서 잡을 수 있음 | 잔여 조건·추가 재현 | bbox 또는 제공 polygon의 특징점 중심 제한은 실제 물체 표면 소속을 보증하지 않는다. | [OpenCvPyramidalMotionEstimator.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/OpenCvPyramidalMotionEstimator.kt) |
| 87 | 이름 있는 객체의 추적 대표점과 깊이 조회 좌표에 픽셀 중심 오차 | 잔여 조건·추가 재현 | 대표점의 x/width 정규화와 축소 셀 내부 샘플 기준 차이는 남는다. | [InterFrameDetectionTracker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/InterFrameDetectionTracker.kt) |
| 88 | 동일 YUV 프레임인데 색 범위 메타데이터가 없으면 검출 3개 누락 | 잔여 조건·추가 재현 | 색 메타데이터가 없거나 미지원이면 BT601_FULL fallback을 쓴다. | [YuvImagePreprocessor.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/YuvImagePreprocessor.kt) |
| 89 | 객체 상자의 98%가 화면 안이어도 가장자리를 넘으면 추적 종료 | 잔여 조건·추가 재현 | 부분 화면 밖 객체의 전체 유효성·추적 종료 조건은 유지된다. 현재 보이는 부분만의 복구는 남는다. | [OpenCvPyramidalMotionEstimator.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/OpenCvPyramidalMotionEstimator.kt) |
| 91 | 프레임 간격이 50ms를 아주 조금 넘으면 추적 시간 예산이 절반 | 잔여 조건·추가 재현 | 50ms를 넘는 간격은 명목 cadence 계산에서 제외되고 기본 예산으로 돌아갈 수 있다. | [AdaptiveVisualTrackingBudget.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/AdaptiveVisualTrackingBudget.kt) |
| 96 | 같은 물체가 급격히 가까워져도 깊이 소스 교체나 첫 접근 시간 때문에 조기 재경고 탈락 | 잔여 조건·추가 재현 | 같은 단계 악화는 이전 위험 근거와 깊이 source 일치를 요구한다. 126번은 실행 전 단계 변경이며 이 조건을 바꾸지 않는다. | [WalkSafeFeedbackPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/WalkSafeFeedbackPolicy.kt) |
| 97 | 낮은 Raw 신뢰도에서 생성한 근거리 주의 메시지가 출력 기준을 통과하지 못함 | 잔여 조건·추가 재현 | 출력 confidence 하한 0.55는 유지된다. 약한 metric CAUTION의 생성·전달 경로 전체를 재현해야 한다. | [WalkSafeFeedbackPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/WalkSafeFeedbackPolicy.kt) |
| 100 | 시계 기준이 다르면 새 GNSS 속도가 거리 예측 제한에 반영되지 않음 | 코드 보완 확인 | 현재 영상 캡처의 elapsed 영수증을 입력까지 전달해 같은 시계에서 GNSS 신선도를 판단한다. 시계 원점·두 처리 경로·누락·미래·오래된 값·보통 속도 대조 5개, 기존 예측 15개·시계 출처 13개가 전체 CI에서 통과했다. 실기기 수치 정확도는 별도다. | [ShortDepthGapState.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/ShortDepthGapState.kt) |
| 101 | 깊이가 잠시 끊기는 동안 휴대폰이 0.01°만 돌아가도 예측을 잃음 | 잔여 조건·추가 재현 | 공간 속도 근거가 없는 축방향 예측은 거의 같은 카메라 축을 요구한다. 회전 문턱은 완화하지 않았다. | [ShortDepthGapState.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/ShortDepthGapState.kt) |
| 102 | 1m 표면을 향한 카메라가 수직에서 0.1° 기울자 위험 거리가 1.75mm로 바뀜 | 잔여 조건·추가 재현 | groundProjection은 수평 앞쪽 투영 거리다. 표면 직선거리와 다른 의미의 극단 장착각 적용 범위를 확인해야 한다. | [DepthGeometry.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/DepthGeometry.kt) |
| 107 | 멀어지거나 멈춘 뒤에도 이전 접근 시간을 계속 출력 | 잔여 조건·추가 재현 | 접근 추세 회귀의 이력·현재 3D 비접근 억제는 함께 남는다. 정지·멀어짐 후 회복 시간을 측정해야 한다. | [TrackerRiskPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/TrackerRiskPolicy.kt) |
| 109 | 원본이 한 픽셀 움직이자 추적용 무늬와 특징점이 전부 사라짐 | 잔여 조건·추가 재현 | 축소 셀당 네 위치를 읽는 회색 영상 복사는 유지된다. 합성 고주파와 실제 영상의 결과를 구분해야 한다. | [GrayTrackingFrame.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/inference/tracking/GrayTrackingFrame.kt) |
| 110 | 측정한 진행 방향으로 1m 뒤의 표면이 정면 경고 후보가 됨 | 잔여 조건·추가 재현 | 뒤쪽 공간 표면이 UNCERTAIN이면 화면 중앙 fallback을 사용할 수 있다. | [UnknownWalkingObstaclePolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownWalkingObstaclePolicy.kt) |
| 111 | 통로 안으로 뻗은 부분은 같은데 바깥쪽 면적이 커지면 후보 탈락 | 잔여 조건·추가 재현 | 중앙 띠 포함 면적/전체 마스크 면적 20% 요구는 유지된다. | [UnknownWalkingObstaclePolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/unknown/UnknownWalkingObstaclePolicy.kt) |
| 113 | 빈 검출 한 번으로 같은 사람의 추적 ID가 끊김 | 잔여 조건·추가 재현 | missedFrames가 있으면 이름 기반 연결을 거절한다. 이력 상속 방어를 유지하며 짧은 누락 복구를 평가해야 한다. | [ObjectTracker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/ObjectTracker.kt) |
| 114 | 최근 검출 9회가 연속 트럭이어도 대표 이름이 승용차에 머묾 | 잔여 조건·추가 재현 | 호환 클래스별 confidence 누적은 시간 감쇠 없이 유지된다. | [ObjectTracker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/ObjectTracker.kt) |
| 116 | 같은 보정 좌표를 넣어도 두 깊이 경로가 이웃한 다른 픽셀을 읽음 | 잔여 조건·추가 재현 | 정규화 좌표에서 round(u×(폭−1))과 floor(u×폭) 관례가 공존한다. 실제 동일 지점 계약을 먼저 맞춰야 한다. | [CoordinateMapper.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/CoordinateMapper.kt) |
| 120 | 깊이가 1.4m 다른 정상 블록 후보가 손상 블록 신고 선택을 막음 | 잔여 조건·추가 재현 | 정상·손상 모순 상태의 신고 거절은 유지된다. 서로 다른 깊이 표면인지 확인하는 후속 재현이 필요하다. | [ReportCandidateController.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/report/runtime/ReportCandidateController.kt) |
| 126 | 발화 전 같은 객체의 경고가 낮아지면 이전 예약이 새 경고 전달을 막음 | 코드 보완 확인 | 실행 전 예약은 같은 ID·같은 단계일 때만 유지한다. 단계 변경·오래된 콜백·완료 간격 보존 회귀 7개가 통과했다. | [WalkSafeFeedbackPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/WalkSafeFeedbackPolicy.kt) |

## 모델·검증 과제 11개

[새 호스트 재평가](../testing/walkmate-vision-model-review-20261116.md)와 [상세 결과](../testing/walkmate-vision-model-review-20261116.json)를 추가했다. 정확한 실행 소스 `487f59b9`에서 활성 YOLO 170회·FastSAM 20회, 합계 190회 실제 추론을 수행했다. 과거 예측 재생이나 모델 파일 해시만으로 평가하지 않았다. 모델·임계값은 그대로다.

| ID | 새 근거 | 판정·남은 범위 |
| --- | --- | --- |
| 05 | 지정 점자 표본 세 개 모두 목표 IoU 0.5 미달 | 표본 문제 재현. 추가 촬영·학습 평가 필요 |
| 06 | 지정 킥보드 목표 최대 채택 IoU 0 | 위치 누락 재현 |
| 07 | 지정 쓰레기통 사진의 채택 0개 | 표본 미탐 재현 |
| 08 | 명시한 가로 9px 합성 흐림에서 16/21→12/21 | 원본의 다른 강도 16→6과 구분. 현장 흐림 미측정 |
| 26 | 정답과 함께 90/180/270도 회전 시 1/21·0/21·1/21 | 방향 민감도 확인. 실제 전처리·역변환·카메라 확인 필요 |
| 36 | 모델·호스트 검증과 물리적 거리 정확도 분리 | 실측 거리 과제 NOT_RUN |
| 37 | 작은 보행자 6/31, 중간 15/20, 큰 11/12 일치 | 선택 표본의 크기별 누락 재현 |
| 38 | 신호등 네 개의 위치 일치 raw 점수가 모두 0.30 미만 | 채택 0/4 재현. 일괄 임계값 완화 없음 |
| 56 | 정답을 함께 가로 −4/+4px 옮기면 15/21·18/21 | 이동 민감도 확인 |
| 105 | 실제 FastSAM 디코더와 YOLO의 위치 후보를 합쳐도 26/110 미달 | 클래스 무관 낙관적 위치 상한. 검출 정확도·분할 IoU 아님 |
| 106 | 지정 트럭에 버스 약 0.8907·IoU 0.9386, 트럭 약 0.0048 | 지정 분류 혼동 재현 |

부분 주석으로 전체 precision/mAP를 만들지 않는다. 배경 crop 3장의 채택은 0개지만 일반 오탐률을 대표하지 않는다. Android CPU/GPU·실제 조명·물리적 시점·거리·발열·발화·현장 경고는 미실시다. 전체 11개 모델 과제를 해결 완료로 기록하지 않는다.

## 다음 실행 순서

1. 마지막 Android 결과는 [CI 분류](../testing/walkmate-vision-ci-triage-20261116.md)에 확정했다. 기존 실패 231개·건너뜀 20개는 별도로 유지하고 원인을 정리한다.
2. 100번 시계 혼용과 67번 최종 게이트 보정은 전체 회귀로 확인했다. 61번은 실제 카메라 시계 출처·콜백 전 지연을 계측해 같은 시계 변환을 검증한다.
3. 48·82번 통로 방향과 73·86번 표면 소속은 정상 장면·반대 사례를 함께 검사한다. 숫자 문턱을 일괄 완화하지 않는다.
4. 모델 과제는 원시 예측·정답·변환을 보존해 비교하고, 거리 정확도·지연·발열·경고 결과는 사용자 실기기 확인으로 남긴다.

