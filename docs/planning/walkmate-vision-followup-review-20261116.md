# 객체 인식·거리 측정 후속 검토

검토 기준: 2026-11-16, PR #4 제품 코드 `0e5b4967637f8a140bf47dbc5303e23567ce53a9`.
원본 127개 재분류는 보존한다. 아래는 수정 후 코드 조건의 정적 대조이며, 실기기·현장 성능 또는 69개 해결 완료를 뜻하지 않는다.

## 조건부 개선 69개

| 후속 상태 | 개수 | 의미 |
| --- | ---: | --- |
| 코드 보완 확인 | 2 | 33·126. 실제 정책 회귀가 통과한 코드 범위 |
| 부분 보완 | 3 | 10·28·55. 관련 수정은 있으나 원래 문제의 나머지 조건이 존재 |
| 잔여 조건·추가 재현 | 64 | 조건이 남거나 최종 영향 재현이 필요. 모두 즉시 결함으로 확정하지 않음 |

33번의 전역 안내 간격과 객체 소속 모호성 방어는 유지된다. 126번은 실행 전 예약 갱신이며 이미 시작한 발화의 무제한 선점을 추가하지 않는다.
관련 독립 JVM 156개 통과와 Android 전체 Gradle 결과는 별개다. 이 표의 각 행마다 새 테스트를 실행한 것은 아니다.
전체 CI에서 249개 실패가 확인됐다. 특히 비수치 안내의 완료·짧은 관측 누락 조합이 실패해, 아래 코드 보완 확인은 통합 회귀 재검증 전의 잠정 판정이다. 69개 해결 완료로 사용하지 않는다.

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
| 61 | 카메라 분석 콜백 전의 대기 시간은 객체 신선도에서 빠짐 | 잔여 조건·추가 재현 | CameraX 분석 시작의 now를 캡처 경과시각으로 전달한다. 분석 콜백 이전 대기는 포함되지 않는다. | [PrimaryCameraFallbackDetectorWorker.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/primary/PrimaryCameraFallbackDetectorWorker.kt) |
| 62 | 분석기 종료가 한 번 2초를 넘으면 같은 카메라 제어기로 인식 재시작 불가 | 잔여 조건·추가 재현 | releaseBlocked 상태는 여전히 시작을 막는다. 작업 배출 확인 없는 강제 해제는 추가하지 않았다. | [CameraFallbackController.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/camera/CameraFallbackController.kt) |
| 63 | 새 객체는 긴급 정지 예외의 100ms 시점에 필요한 접근 시간을 만들 수 없음 | 잔여 조건·추가 재현 | 100ms 예외에도 독립 접근 시간·Raw 신뢰도·2회 근거가 필요하다. 새 객체 즉시 STOP 경로가 아니다. | [WalkSafeFeedbackPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/WalkSafeFeedbackPolicy.kt) |
| 64 | 다른 장애물이 훨씬 급해져도 같은 정지 단계의 기존 안내를 선점할 수 없음 | 잔여 조건·추가 재현 | 같은 단계 발화 선점의 대상 제한은 유지된다. 다른 급박한 객체에 대한 제한 선점은 별도 설계 대상이다. | [WalkSafeFeedbackPolicy.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/WalkSafeFeedbackPolicy.kt) |
| 66 | 가깝게 겹친 서로 다른 YOLO·FastSAM 객체를 한 경고로 합칠 수 있음 | 잔여 조건·추가 재현 | 모델 간 중복 경고 병합은 같은 캡처의 1대1 근거를 전제로 한다. 다른 표면의 근접 겹침은 결합 재현이 필요하다. | [RiskFeedbackDeliveryController.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/feedback/delivery/RiskFeedbackDeliveryController.kt) |
| 67 | 점자블록 비동기 처리 완료가 별도로 유효한 미학습 경고를 취소할 수 있음 | 잔여 조건·추가 재현 | 점자 비동기 게시와 독립 미학습 후보의 최종 게이트 조합은 별도 통합 재현이 필요하다. 121번 수정만으로 닫지 않는다. | [UnknownCaptureCoordinator.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/runtime/vision/unknown/UnknownCaptureCoordinator.kt) |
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
| 100 | 시계 기준이 다르면 새 GNSS 속도가 거리 예측 제한에 반영되지 않음 | 잔여 조건·추가 재현 | AR frame timestampMs와 GNSS elapsedRealtimeMs의 직접 차이 계산이 남는다. 같은 시계로 신선도를 판단하도록 후속 재현·수정이 필요하다. | [ShortDepthGapState.kt](../../apps/android/app/src/main/java/kr/co/hanium/dreamup/walksafe/depth/ShortDepthGapState.kt) |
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

현재 기본 모델은 `walkmate_yolo26n_21cls_768_float32.tflite`다. 설정의 SHA-256과 실제 파일은 일치한다. 기존 `host_validation.json`의 해당 모델 기록도 확인했다. 바이트 일치는 정확도 검증이 아니다.

이번에는 새 추론을 실행하지 않았다. 과거 결과는 과거 결과로 유지하며, 새 평가 결과 칸을 통과로 채우지 않는다. 현재 로컬 Python에는 TFLite 실행기와 Pillow가 없어 별도 평가 환경도 필요하다.

| ID | 과제 | 현재 근거의 한계 | 다음 평가 |
| --- | --- | --- | --- |
| 05 | 점자블록 세 종류에서 위치 기준 미달 | host_validation.json에서 세 표본의 낮은 IoU를 확인했습니다. 해당 표본의 위치 오차는 유효하지만 모든 점자블록에서 실패한다는 결론으로 확대할 수 없습니다. | 표본별 주석·검출 위치를 재평가하고 모델 학습·전처리 개선 과제로 묶습니다. |
| 06 | 킥보드 검출이 목표 킥보드와 겹치지 않음 | 기존 결과에 positive_10의 대상 IoU=0과 target_hit=false가 있습니다. 킥보드가 항상 검출 불가한 것이 아니라 지정 표본의 위치 일치 실패입니다. | 같은 표본과 추가 킥보드 장면에서 위치와 오탐을 함께 평가합니다. |
| 07 | 쓰레기통 표본에서 검출 0개 | 기존 결과에서 positive_18의 accepted=0을 확인했습니다. 단일 표본의 미탐은 맞지만 쓰레기통 클래스 전체의 인식 불능을 입증하지는 않습니다. | 추가 쓰레기통 표본을 확보하고 미탐·오탐 균형을 평가합니다. |
| 08 | 가로 방향 흐림에 목표 위치 일치가 급감 | 원본 모델 표를 재집계해 16→6과 일치함을 확인했습니다. 21장에 강한 합성 흐림을 준 결과이므로 실제 보행 전체의 인식률로 일반화할 수 없습니다. | 합성 흐림과 실제 촬영 흐림을 구분해 재평가합니다. 이 수치만으로 추론을 차단하지 않습니다. |
| 26 | 세로 촬영 원본의 방향에 따라 객체 후보가 바뀜 | 센서 축의 ARGB를 제출하는 것은 확인했습니다. 회전 후 후보 수가 달라지는 현상만으로 좌표 변환 오류나 현장 경고 실패를 확정할 수는 없습니다. | 정방향 전처리와 역변환을 한 쌍으로 비교하고 마스크 위치·추론 지연까지 평가합니다. |
| 36 | 모델 파일 일치와 실제 거리 오차를 구분할 검증이 필요 | 모델 바이트·호스트 일치와 실기기 거리 정확도가 다른 증거라는 지적은 맞습니다. 이는 개별 코드 결함이 아니라 남은 검증 작업입니다. | 사용자가 수행할 거리·촬영 조건별 실기기 확인 항목으로 이관합니다. |
| 37 | 작은 보행자 인식 누락이 큰 보행자보다 많음 | 작은 보행자 미탐은 중요한 평가 주제입니다. 인용한 계측 소스는 평가 방법이며 원본의 6/31 등 수치는 이번 실행에서 다시 산출하지 않았습니다. | 소형·중형·대형 표본을 분리해 원시 결과와 함께 재평가합니다. |
| 38 | 신호등 정답과 겹치는 후보 4개가 운영 점수 기준에서 모두 탈락 | 정답 자료와 원본의 점수 보고는 있으나 정답 JSON만으로 네 후보 점수를 재검증할 수 없습니다. 0.30을 0.016 수준으로 낮추는 해결책은 오탐 위험이 큽니다. | 신호등의 거리·크기별 원시 출력을 재평가합니다. 색상·횡단 가능 안내와도 구분합니다. |
| 56 | 같은 영상을 가로 4픽셀만 옮겨도 목표 검출이 사라지거나 생김 | 작은 평행 이동에 따른 검출 변화는 모델 강건성 실험입니다. manifest는 입력·주석을 제공할 뿐 원본의 이동별 결과를 이번에 다시 산출한 것은 아닙니다. | 같은 입력·주석을 함께 이동하는 재현 실험과 실제 흔들림 장면을 구분해 평가합니다. |
| 105 | YOLO와 FastSAM을 함께 대조해도 정답 110개 중 26개 위치가 기준 미달 | 두 모델을 합쳐도 미탐이 남는다는 원본 결과는 평가 과제입니다. 정답 JSON에는 예측 결과가 없으며 이름 있는 박스와 분류 없는 마스크의 평가 의미도 다릅니다. | 원시 예측·일대일 대응·클래스 기준을 보존해 재평가하고 실제 깊이·안내 결과와 별도로 기록합니다. |
| 106 | 정답 트럭의 상자를 정확히 잡고도 버스로만 분류 | 해당 annotation이 truck인 것은 확인했습니다. 버스 예측 점수·IoU는 원본 보고이며 이번에 다시 추론하지 않았으므로 일반적인 트럭 분류 불능으로 확대하지 않습니다. | 차량 혼동 행렬과 해당 사진의 원시 출력을 재평가합니다. |

## 다음 실행 순서

1. 전체 Android CI의 Debug·AndroidTest 조립, strict JVM, Release, 별도 SDK 어댑터 결과를 먼저 확정한다.
2. 코드 재현 우선 대상은 100번의 시계 혼용, 67번 최종 후보·게이트 결합, 61번 CameraX 콜백 이전 지연이다. 재현 후 관련 경로만 최소 수정한다.
3. 48·82번 통로 방향과 73·86번 표면 소속은 정상 장면·반대 사례를 함께 검사한다. 숫자 문턱을 일괄 완화하지 않는다.
4. 모델 과제는 원시 예측·정답·변환을 보존해 비교하고, 거리 정확도·지연·발열·경고 결과는 사용자 실기기 확인으로 남긴다.

