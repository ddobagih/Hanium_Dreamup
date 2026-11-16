# Android 전체 테스트 실패 분류

검토일: 2026-11-16. 아래 결과는 기능 개선 검증이며 실제 휴대전화·출시 승인 근거가 아니다.

**최신 앱 검증은 `fc6677f9e925c28ef9b6e4f6014a063407e9f4e2`의 [43896604478](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43896604478)이다. strict JVM 13,157개 중 기준과 동일한 실패 231개·건너뜀 20개, 추가 실패 0개다. 전체 CI는 FAIL이다.**

| 실행 | 정확한 소스 | strict JVM | SDK adapter |
| --- | --- | --- | --- |
| [최초 수정본 43825439224](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43825439224) | `0e5b4967637f8a140bf47dbc5303e23567ce53a9` | 13,131개 / 실패 249 / 건너뜀 20 | 20개 통과 |
| [기준 43859494017 baseline](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43859494017/job/133272252013) | `bdf531d3b392bfd314ee479376ed964cc90bfe37` | 13,066개 / 실패 231 / 건너뜀 20 | 20개 통과 |
| [비교 수정본 43859494017 reviewed](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43859494017/job/133272252322) | `8d7dd70668ee51da39ac51004e909c8226a1f8b2` | 13,131개 / 실패 248 / 건너뜀 20 | 20개 통과 |
| [2단계 첫 보정 43864434395](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43864434395) | `6e4e90ef4d04c9b9371490f04f4cd2c3817da46e` | 13,140개 / 실패 236 / 건너뜀 20 | 20개 통과 |
| [2단계 두 번째 보정 43869188338](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43869188338) | `8380a0babebb749db041154a2f9aac31c8b063f8` | 13,147개 / 실패 231 / 건너뜀 20 | 20개 통과 |
| [100·67 보정 43874267728](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43874267728) | `2d1156929f05b51b326e8538e4b747caede4a6fb` | 13,155개 / 실패 231 / 건너뜀 20 | 20개 통과 |
| [최종 전경 보완 43896604478](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43896604478) | `fc6677f9e925c28ef9b6e4f6014a063407e9f4e2` | 13,157개 / 실패 231 / 건너뜀 20 | 20개 통과 |

기준과 수정본은 같은 JDK 21·SDK 36·고정 모델·worker 1개·Gradle 1.5GiB·Kotlin 4GiB 설정으로 실행했다. 기준 실패 231개는 두 수정본에서 같은 테스트 ID·오류로 남는다. Debug·AndroidTest·unsigned Release APK 조립과 Release BuildConfig 격리는 완료됐지만 전체 CI는 실패다.

최초 249개 목록은 [CSV](walkmate-vision-ci-failures-20261116.csv)에 보존했다. 비교에서 추가 실패 17개, 최초 실행에만 나타난 기기점검 handoff 1개를 구분했다. 첫 보정은 추가 17개 중 13개에서 더 이상 실패를 내지 않았지만 4개가 남고 정책 회귀 1개가 추가돼 기준 외 실패는 5개다.

## 첫 보정의 실제 결과

- 실제 비수치 음성 완료·관측 손실·재등장 회귀 4개가 통과했다. policy suite는 31개 중 별도 반복 프레임 ID 검사 1개가 실패했다.
- 유효 자세를 제공한 긴급 접근·접근 소비 계약·깊이 나이·긴급 피드백 suite는 각각 6·4·2·3개 통과했다. 자세 없는 거리 보존·TTC 보류 대조도 포함한다.
- 독립 횡단보도 suite 11개, Raw/Full 영역 확인 suite 19개가 통과했다.
- 업로드 취소는 전체 실행에서 실패했지만 별도 JVM의 동일 테스트 1개는 통과했다. 단독 결과로 전체 결과를 덮지 않았다.

## 두 번째 보정과 근거

| 남은 항목 | 확인한 원인·처리 | 검증 상태 |
| --- | --- | --- |
| 분산 근접 깊이 | 모서리로만 이어지는 격자를 하나의 근접 표면으로 채택했다. 유효한 축 방향 지지 또는 분기 없는 얇은 선을 요구하며, 애매한 근접층이 사라졌다고 먼 전체 거리를 승인하지 않는다. | 실제 Java 장면·기존 전경 회귀 통과, Android 통합 대기 |
| 분기한 점자 마스크 | 하나의 원근 평면을 마스크 깊이 히스토그램이 40픽셀 근접층으로 분리했다. 모든 유효 점의 역깊이가 한 평면과 인코딩 1mm 이내로 일치할 때만 인공 층을 제거한다. 표본 수·지지·퍼짐 게이트는 계속 적용한다. | 같은 비교 장면 통과, Android 통합 대기 |
| 반복 프레임 뒤 ID | 완료된 전달 ID를 간격 만료 후 TTL만큼 더 보존했다. 관측이 끊겼고 완료 간격도 지난 ID는 새 관측에 재사용하지 않는다. | 기존 반복 프레임 검사로 재검증 대기 |
| 자세 없는 2m STOP | TTC가 null인 것은 이미 확인됐다. 고신뢰 2m 거리가 기존 stopConfidence 규칙으로 STOP을 내는데 WARNING을 기대한 테스트가 잘못됐다. STOP과 빈 TTC를 함께 검증한다. | 제품 정책 변경 없음, 재검증 대기 |
| 업로드 취소 재시도 | 취소 정리는 별도 executor에서 실행되는데 테스트가 즉시 슬롯 해제를 가정했다. 큐가 정리되기 전 재시도 거절·정리 후 해제를 수동 executor로 순서대로 검증한다. | 제품 취소 코드 변경 없음, 재검증 대기 |

직접 비교용 Java 검증은 [수정 전 43866640184](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43866640184)에서 기준 4개 통과·수정본 14개 중 2개 실패를 확인했다. [보정 후 43867761319](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43867761319), 정확한 head `b9e9fbbb9a99cc1b2d420fd85e9c808be8ce2166`에서 기준 4개·보정본 17개가 통과했다. 새 장면 4개와 기존 전경 10개, 추가 보존 대조 3개다. 실제 0.7m 전경 180픽셀·최소 30픽셀·얇은 대각선을 유지했다. 잘못된 보정 출처 문자열로 게이트에서 차단됐던 초기 탐색 실행은 깊이 판정 증거로 사용하지 않는다.

## 두 번째 보정의 Android 통합 결과

추가 회귀는 0개다. 실패 231개 전부 기준과 ID·오류가 일치하며 기준에만 있는 실패·변경된 오류도 없다. 첫 보정의 남은 5개가 모두 통과했다. 깊이/점자 관련 suite는 각각 7·3개, Java 전경 13개·비교 장면 4개, 비수치 정책 31개·실제 발화 4개·전달 13개, 업로드 취소 클래스 37개 모두 통과했다. 단독 취소 사례도 1개 통과했다. Debug·AndroidTest·unsigned Release 조립과 Release BuildConfig 격리도 끝났다. 전체 CI의 기존 실패·건너뜀은 그대로 남긴다.

## 조건부 100·67 후속

100번은 GNSS elapsed 시각을 AR Frame 시각에서 빼는 혼용이다. 현재 영상 캡처의 elapsed 영수증을 ObjectDepthInput까지 전달해 같은 시계로 신선도를 확인한다. 시계 원점 차이·미래·오래된 값·누락·낮은 품질·보통 속도 대조 5개를 준비했다. 과거 깊이 시각이나 평가 시각으로 현재 캡처 시각을 대체하지 않는다.

67번은 비동기 점자 완료 게시가 독립 미학습 후보 없이 공유 게이트를 다시 계산한 경로다. 같은 walk·원래 기한 내 독립 배치를 한 번 읽고 게이트와 실제 전달에 같은 배치를 쓴다. 새 대조 3개는 유효 배치, 만료·미래 완료·다른 walk, 기기 조건 불허를 비교한다. 두 수정의 실제 컴파일·전체 회귀는 다음 CI에서 검증한다.

61번은 분석 콜백 이전 대기 제외가 여전히 남는다. CameraX 1.6.1의 ImageInfo.timestamp를 시스템 elapsed 시각으로 일괄 치환하지 않는다. [Camera2의 SENSOR_TIMESTAMP 계약](https://developer.android.com/reference/kotlin/android/hardware/camera2/CaptureResult#SENSOR_TIMESTAMP())에서 REALTIME과 UNKNOWN은 다른 시계 조건이다. 기기 타임스탬프 출처·휴면 전후·의도적 큐 대기를 측정해 출처별 변환을 검증한 뒤 구현한다. 현재는 검토 완료·코드 미해결이다.

## 다음 확인

다음 Android CI에서 100·67 수정과 기존 231개 실패의 관계를 다시 확인한다. 기존 실패 231개는 해결된 것으로 처리하지 않으며, 기기점검 handoff 재현도 계속 기록한다. 이번 비교를 끝낸 뒤 조건부 69개 중 시계 100번 → 통합 경고 게이트 67번 → CameraX 지연 61번을 순서대로 검토한다. 모델 11개는 가중치·설정 해시 확인과 실제 정확도 평가를 구분하고, CameraX·ARCore·발화·발열·지연은 실기기 확인이 남는다.


## 100·67 실제 통합 결과와 마지막 전경 보완

13,155개 중 실패 231개는 기준과 같은 ID·오류이며 추가 실패·변경된 오류는 0개다. 100번 새 회귀 5개·기존 예측 15개·기존 시계 출처 13개, 67번 게시 수명 12개가 통과했다. SDK adapter 20개·별도 업로드 취소 1개도 통과했다. 전체 CI는 기존 실패 때문에 FAIL이다.

정상 형태를 더 대조해 얇은 X/Y 전경을 보류하는 부작용을 찾았다. [수정 전 43876743998](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43876743998)은 실제 Java 19개 중 새 2개 실패다. [보완 후 43877067524](https://github.com/ddobagih/Hanium_Dreamup/actions/runs/43877067524), 정확한 소스 `11c1755be85e8c96a8ce6e970081c66dbd4a5948`에서는 기준 장면 4개·수정본 19개가 통과했다. 충분한 축 방향 지지와 고립된 얇은 접합부를 보존하고, 축 방향 지지 없이 인접해 분기하는 격자는 계속 모호하게 처리한다. 최소 표본·신뢰도·거리 임계값은 유지했다.

마지막 전경 보완의 Android 전체 결과는 아래 최종 통합 결과에 기록했다. 모델은 [11개 과제 실제 재평가](walkmate-vision-model-review-20261116.md)에 별도 기록했다.


## 최종 통합 결과

- Debug·AndroidTest·unsigned Release APK 조립과 Release BuildConfig 격리가 완료됐다. 실패 task는 strict JVM 검사뿐이다.
- strict JVM: 1,458개 suite, 13,157개 중 실패 231·오류 0·건너뜀 20. 기준 실패와 ID·오류가 모두 같고 기준 누락·추가 실패가 없다.
- 전경 15개·별도 깊이 장면 4개·미학습 독립 영역 7개·점자 접선 3개가 통과했다. X/Y 접합부 보완 이후 잡음·평면·최소 전경·대각선 대조도 유지된다.
- 100번 5개·기존 시계 출처 13개·예측 15개, 67번 12개, 비수치 정책 31개·실제 음성 완료 4개·전달 컨트롤러 13개가 통과했다.
- 별도 SDK adapter 20개와 중복 관찰용 단독 취소 1개도 통과했다. 이를 전체 strict 수에 더하지 않는다.
- 남은 기존 실패는 assertion 204개, IllegalArgumentException 10개, NoSuchMethodException 10개, RuntimeException 2개, NoSuchElementException 3개, InvocationTargetException 1개, NullPointerException 1개다. 오류 종류는 증상 분류이며 제품/시험 원인 확정이 아니다.
- 모델의 실제 추론 코드·설정·가중치·FastSAM 디코더 Git blob이 실행 브랜치와 PR에서 동일함을 대조했다.
- 이후 결과 기록 커밋은 문서·CSV만 갱신한다. 검증한 앱·빌드·시험 코드·CI 구성·모델 자산을 바꾸지 않고 동일한 빌드를 중복 실행하지 않는다. 이 기록을 새 앱 버전의 시험 통과나 전체 CI PASS로 사용하지 않는다.

남은 확인은 기존 231개 실패의 별도 원인 정리, 61번 카메라 시계/콜백 전 지연, 36번 거리 실측과 실제 단말의 조명·시점·발열·처리 지연·음성이다. 69개 조건부 개선이나 모델 11개 과제를 모두 해결했다고 표시하지 않는다.
