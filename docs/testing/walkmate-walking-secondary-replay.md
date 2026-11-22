# 보행 녹화의 FastSAM 보조 경고 재생

Android 에뮬레이터에서 실제 SANPO-Real RGB를 설치된 FastSAM CPU 모델에 입력한다. 결과 마스크와 같은 프레임의 ZED 스테레오 깊이를 `UnknownObjectDepthPipeline`과 `UnknownObjectFeedbackPolicy`에 전달한다. 각 장면 시작 시 추적·경고 이력을 초기화한다. 모델 소유자는 계측 종료까지 유지한다.

## 입력 만들기

저장소 루트에서 Python, NumPy, Pillow를 사용한다. `--with-references`가 받는 사람 마스크와 CREStereo는 호스트 채점에 쓴다. 119프레임의 역·공원·빈 보행로는 `main`, 다른 세 보행 장면 127프레임은 `walking-controls`로 생성한다. 배포 시 `source-info.json`의 출처와 가공 내용을 함께 보관한다. [SANPO-Real 원자료](https://github.com/google-research-datasets/sanpo_dataset)

```bash
suite=main
out="$PWD/replay-$suite"
cache="$PWD/sanpo-source"
python3 scripts/prepare_walkmate_sanpo_replay.py \
  --suite "$suite" --output "$out" --cache "$cache" --with-references
```

원래 왼쪽 가슴 카메라 영상은 2208×1242다. 입력 PNG는 1104×621, 깊이는 같은 광선에 정합한 320×180 mm 단위 little-endian uint16이다. 0은 깊이 결측이다. 세션의 15fps와 원본 프레임 번호로 산출한 상대 시각을 사용한다. 포즈는 해당 프레임의 광학 좌표계를 정의한다. 프레임 사이의 보행자 위치, 중력·보행 방향, ARCore Raw confidence 및 착용자 중심으로부터의 실측 거리는 이 자료에서 미검증이다.

## 에뮬레이터 실행

아래 명령은 저장소 루트에서 실행한다. `serial`에 실행할 에뮬레이터를 지정한다. `ANDROID_HOME`과 `adb`가 설정되어 있어야 한다. 두 APK를 같은 작업본에서 빌드한다. 검증 자료 중 `recorded-input`만 앱의 임시 디렉터리에 넣는다.

```bash
serial=emulator-5554
pkg=kr.co.hanium.dreamup.walksafe
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
input="secondary-$suite"
(cd apps/android && ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest)
adb -s "$serial" install -r apps/android/app/build/outputs/apk/debug/app-debug.apk
adb -s "$serial" install -r apps/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$serial" shell run-as "$pkg" mkdir -p "cache/$input"
tar -C "$out/recorded-input" -cf - . |
  adb -s "$serial" shell -T "run-as $pkg tar -xf - -C cache/$input"

for mode in live nominal; do
  adb -s "$serial" shell am instrument -w -r \
    -e allowWalkingSecondaryReplay true -e secondaryTiming "$mode" -e secondaryInput "$input" \
    -e class "$pkg.depth.RecordedWalkingSecondaryAndroidTest" "$runner"
  adb -s "$serial" exec-out run-as "$pkg" cat "cache/secondary-walking-$mode.json" > "$out/$mode.json"
done
adb -s "$serial" exec-out run-as "$pkg" cat cache/secondary-walking-masks.zip > "$out/masks.zip"
```

두 실행 모두 계측 로그에 `OK (1 test)`가 있어야 한다. `nominal`은 모든 RGB에 대해 실제 모델을 실행한 뒤 해당 입력의 참조 시각으로 마스크와 깊이를 맞춘다. `live`는 원래 속도로 최신 도착 프레임을 제출하고 에뮬레이터 경과 시각으로 신선도 마감을 적용한다. 생략, 모델 거절, 깊이 처리 중 만료는 JSON에 별도로 기록한다. 이는 파일 재생이며 실기기의 카메라 획득 시간·발열 측정은 별도 검증이 필요하다.

## 채점

주 장면의 판정 대상은 역 사람 #18의 원본 402번 프레임부터, 공원 사람 #5의 65번 프레임부터다. 사람 인스턴스별 실루엣과 실제 제안의 픽셀 IoU가 0.50 이상일 때 한 제안을 한 사람에게만 대응시킨다. 자동 전파 주석도 포함한 집계와 사람이 직접 작성한 키프레임 집계를 함께 출력한다. 작은 객체가 축소 과정에서 사라질 수 있어 분모는 입력 해상도에서 보이는 사람 수다.

```bash
python3 scripts/score_walkmate_secondary_masks.py \
  --package "$out" --cache "$cache" --nominal "$out/nominal.json" --masks "$out/masks.zip" \
  --target station,18,402 --target park,5,65 --per-mask "$out/mask-overlaps.json"
```

다른 장면 전체를 채점할 때는 `--target`을 생략하거나 그 장면에서 사전에 정한 ID·시작 프레임을 지정한다. ZIP의 `<id>/<index>.bits`는 CPU 이미지의 `roi=[left,top,rightExclusive,bottomExclusive]` 내부를 행 순서로 포장한 마스크다. 바이트 안에서는 하위 비트부터 읽고 행 사이에는 패딩이 없다. `score`는 제안 점수다. 원래 빛깔이 보인 영역, 추적 번호, 측정 거리와 발화는 각각 다른 관측이다.

`admitted`는 하위 보조 경고 정책이 넘긴 객체다. `offeredUnderImmediateReceipt`는 수락을 즉시 모의했을 때 공통 발화 정책이 선택한 이름 없는 안내다. 이 계측의 수치만으로는 TTS 시작·가청 음절·사람의 이름이 들어간 경고나 착용자 기준 ±5%를 판정할 수 없다.

## 2026-11-22 동일 입력 전후 결과

직전 프레임에서 추적 번호를 배정하지 못한 마스크와 현재 마스크가 서로 유일하게 일치하면 현재 관찰부터 새 번호를 시작한다. 이 경로는 두 프레임의 간격이 250ms 이내이고 IoU가 0.70 이상이며 두 방향 모두 차순위와 0.15 이상 차이가 날 때 적용한다. 기존 거리·속도·경고 이력을 넘겨받지 않는다.

| 주 장면 | 판정 구간 | 전체 사람 마스크 추적 번호 | 같은 전체 마스크의 새 FullDepth 측정 | 실제 3개 지지점이 지정 사람에 속하고 같은 광선의 CREStereo와 ±5%인 건수 |
| --- | --- | --- | --- | --- |
| 역 사람 #18 | 지정 사람 24프레임에서 전신 제안 10개 | 9 → 9 | 6 → 6 | 지지점으로 출력을 재현한 6개 중 6개 → 6개 중 6개 |
| 공원 사람 #5 | 지정 사람 28프레임에서 전신 제안 28개 | 3 → 23 | 3 → 9 | 3개 중 3개 → 9개 중 9개 |

`nominal`의 `measuredRaySupport`는 해당 프레임 FullDepth 출력이 실제 3개 지지점과 일치할 때 그 좌표와 광선 거리·축 깊이를 저장한다. 호스트는 3개 모두 지정 인스턴스에 속하는지 확인한 뒤 등록된 같은 광선의 CREStereo 최근접값과 비교한다. 최대 차이는 역 1.31%, 공원 3.23%였다. 공원에서 사람 전체 표면의 광선 거리 중앙값을 기준으로 하면 ±5% 안에 든 건수는 1/3 → 3/9였다. 두 스테레오 알고리즘은 같은 카메라 쌍을 사용했다. 역의 6건 중 2건은 사람이 작성한 주석이었다. 공원 기준의 3건은 수동 주석 1건과 전파 주석 2건, 변경 후 9건은 모두 전파 주석이다.

공원 지정 대상의 전체 마스크 또는 그 부분영역에서 얻은 새 거리까지 포함하면 전후 모두 28/28프레임이다. 수동 주석인 90번 프레임에서도 측정값 1.701m가 부분영역으로 전달됐다. 달라진 것은 전신 마스크에 연결한 신선 측정, 보행 화면용 마스크 선택(3/28 → 7/28), 해당 마스크에 실제 배정한 보행 위험 후보(0/28 → 7/28)였다.

고정 간격 재생에서 최종 일반 STOP 제안은 전후 모두 공원 75·86번에만 나왔다. 첫 번째는 지정 사람 #5에 대부분 겹친 작은 마스크, 두 번째는 다른 사람 #7이었다. 별도 보행 127프레임의 세 장면에서는 전후 모두 최종 제안이 없었다. 119프레임의 실시간 전체 모델 재생을 전후 두 번씩 반복했을 때 양쪽 모두 WARNING·STOP은 0회였다. 이후 한 번 역 406번의 사람 조각에서 일반 CAUTION이 발행됐다. 기준 앱의 별도 실행에서도 같은 프레임·마스크에서 CAUTION이 발행됐다. 실시간 경고 누락과 사람 이름 발화는 이 변경으로 해결되지 않았다.
