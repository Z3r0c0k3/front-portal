# DoorWatch 얼굴 인식 모델과 검증

## 현재 선택

프론트 2의 카메라에서만 얼굴을 확인한다. APK에는 OpenCV Zoo의 YuNet 2023mar와 SFace 2021dec만 포함한다. [빌드 스크립트](app/build.gradle.kts)에서 버전과 SHA-256을 고정하고 [라이선스 원문](app/src/main/assets/doorwatch-licenses)을 함께 넣는다.

| 구성 | 배포 조건 및 판단 |
| --- | --- |
| [YuNet](https://github.com/opencv/opencv_zoo/blob/48b10fa505aeb51fbd127fc60a5c660040e823b7/models/face_detection_yunet/LICENSE) | MIT. 저작권과 라이선스 고지를 유지한다. |
| [SFace](https://github.com/opencv/opencv_zoo/blob/48b10fa505aeb51fbd127fc60a5c660040e823b7/models/face_recognition_sface/LICENSE) | Apache 2.0. 라이선스와 해당 고지를 유지한다. 모델 파일은 변경하지 않는다. |
| [SCRFD 2.5G KPS와 500M KPS](https://github.com/deepinsight/insightface/tree/master/detection/scrfd) | [InsightFace 조건](https://github.com/deepinsight/insightface#license)에서 코드의 MIT와 공개 사전 학습 가중치의 비상업 연구용 조건을 구분한다. 검출기 실행 코드를 포함하며 가중치는 사용자가 권한에 따라 준비한다. |
| [EdgeFace-XS-GAMMA 0.6](https://huggingface.co/Idiap/EdgeFace-XS-GAMMA) | Idiap 가중치는 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/). 출처 표시, 비영리 이용, 변경 시 표시 및 변경물 공유 시 동일 조건이 적용된다. [코드](https://github.com/otroshi/edgeface)의 BSD 3-Clause와 구분한다. 비영리 모델 팩 형식으로 불러올 수 있다. |

후보 가중치는 빌드나 실행 시 내려받지 않는다. 사용 범위가 확정되면 배포 주체와 가중치의 정확한 출처, 버전, 조건을 다시 확인한다.

## 프레임 처리

- 기존 방식은 CameraX 기기 노출 보정, 감마 곡선, 저조도 휘도 채널 CLAHE, YuNet, 원본 영상의 5점 정렬, 얼굴 영역 별도 보정, SFace 순이다. 기본 모델의 조명별 비교는 이 단계를 공유한다. 추가 모델의 비교는 같은 프레임으로 두 파이프라인을 연속 실행한다.
- 추가 등록은 보정 전 정렬된 얼굴 영역의 평균 밝기 2~50에서 야간, 70~240에서 주간을 받는다. 밝기 단위는 0~255이다. 자동 대조는 50 이하와 70 이상에서만 환경을 바꾼다. 경계 구간에서 시작한 경우 60을 기준으로 초기화한다. 기기 노출과 장면에 따라 달라지는 값으로, 실측한 조도(lux)가 아니다.
- 해당 조명의 프로필을 고른 뒤 눈 사이 거리에 대한 코의 상대 위치가 가장 가까운 방향을 쓴다. 등록이 없거나 읽을 수 없을 때만 기본 등록을 쓴다. 대조에 실패해도 다른 프로필로 재시도하지 않는다. 각 추가 등록은 최초 등록한 정면과 기존에 있는 같은 방향 모두에 일치해야 한다.
- 현재 프레임과 직전 두 프레임 중 하나 이상이 일치해야 자동 경계에 본인으로 보고한다. 단독 일치만 있는 동안은 판정을 보류한다. 미인식은 즉시 미인식으로 보고한다. 2초 넘는 중단, 여러 얼굴, 분석 오류, 프로필 전환 시 이전 일치를 재사용하지 않는다. 관리 잠금 해제는 요청 후의 각 동작을 두 장씩 별도로 검사한다.
- 기존 정면 한 개(v1)와 방향별 세 개(v2)의 암호화된 SFace 등록은 유지한다. 주간과 야간은 별도 파일과 Keystore 키로 저장한다. **기본 등록만 사용**을 켜면 기존 동작으로 복귀한다. 자동 학습은 하지 않는다.

## 기기에서 비교할 항목

1. 같은 프론트 2 기기에서 주·야간과 정면·좌·우를 조합한 여섯 조건으로 확인한다. 각 조건에서 본인과 사전 동의한 다른 사람을 분리하고, 카메라 거리와 각도 및 화면 밝기를 고정한다. 등록, 보정, 독립 평가용 촬영을 분리한다.
2. 관리 창의 **조명별 얼굴 인식 비교**에서 두 방식의 거부·수락 프레임 수, 제외 수, 전체 분석 시간의 평균·최대 및 추가 모델을 쓰는 경우 모델별 소요 시간, Android 발열 상태를 확인한다. 분석 시간은 분석기 진입부터 UI 전달까지이고 네트워크 및 경계 전환 대기는 빠진다. 발열은 Android 10 이상에서 지원되는 OS 단계로, 온도를 직접 측정하지 않는다. 최초 일치 후 재확인은 새 방식에서 아직 미확인으로 센다.
3. 짧은 연속 프레임은 독립적인 인증 시도가 아니다. 별도 시도 단위로 본인 거부율, 타인 오수락률과 검출 실패율을 평가한다. 실기기에서 장시간 실행 시 발열 단계 변화와 처리 시간 저하도 따로 확인해야 한다. 화면의 임시 집계는 원본 프레임, 특징 벡터, 점수 CSV를 저장하거나 전송하지 않는다.
4. YuNet의 검출 신뢰도 0.80과 SFace의 코사인 유사도 0.50은 기존 설정이다. 합성 벡터로 0.50 경계의 코드 동작을 확인한다. 실제 환경에 맞는 오수락률을 입증하지는 않는다. 별도 허가된 실험에서 수집한 점수가 있을 때 [오프라인 도구](../../tools/doorwatch-eval/README.md)로 검출기별·인식기별 임계값을 따로 보정하고, 다른 세션에서 검증한다. 도구가 앱 설정을 변경하지 않는다.

## 선택 모델 설치와 라이선스

기본 APK와 Git 저장소에는 추가 가중치와 모델 팩을 넣지 않는다. 앱에서 자동 다운로드하지 않는다. 사용자가 PC에서 준비한 파일만 관리 창에서 확인하고 설치한다. 준비한 모델의 이용 조건은 파일 형식을 바꾸거나 앱에 넣어도 유지된다.

- [SCRFD 검출기 자료](https://github.com/deepinsight/insightface/tree/master/detection/scrfd)의 500M KPS와 2.5G KPS를 지원한다. Jia Guo 등 InsightFace 연구진의 공개 가중치는 [라이선스](https://github.com/deepinsight/insightface#license)에 따라 **비영리 연구 전용**이다. 개인이 비영리로 사용하더라도 일상적인 출입 감시까지 허용된다고 단정할 수 없다. 상시 운용에는 해당 범위의 권한을 가진 모델을 사용한다. InsightFace 라이브러리의 MIT 및 [SCRFD 학습 코드의 Apache 2.0](https://github.com/deepinsight/insightface/blob/master/detection/scrfd/LICENSE)과 구분한다. Kotlin 디코더는 좌표 복원과 중복 검출 제거를 앱용으로 구현했다.
- EdgeFace-XS-GAMMA 0.6 © 2024 Anjith George, Christophe Ecabert, Hatef Otroshi Shahreza, Ketan Kotwal, Sébastien Marcel, Idiap Research Institute. [원본 체크포인트](https://huggingface.co/Idiap/EdgeFace-XS-GAMMA/tree/735c1b59bdc798260e56f12533fddfe8a8c4c568)와 여기서 생성한 ONNX에 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/deed.ko)을 적용한다. ONNX로 변환할 때 고정된 입력 격자의 위치 인코딩을 미리 계산하고 XCA 정규화의 중복 Expand를 제거한다. 변환본을 공유할 때 저작자와 출처, 변경 내역, 이용 조건을 유지한다.
- 설치 전후에 **출처와 라이선스 보기**로 모델 팩 안의 `NOTICE.txt`를 열 수 있다. 신고된 모델 이름이나 자체 해시는 공급자 신원을 보증하지 않는다. 직접 준비한 파일만 설치하고 PC와 기기의 전체 SHA-256을 대조한다.

### PC에서 준비

1. [EdgeFace 변환 방법](../../tools/doorwatch-eval/edgeface/README.md)에 따라 공식 체크포인트를 검증하고 고정 크기 ONNX를 만든다. 입력은 5점으로 정렬한 112×112 RGB에 (x − 127.5) / 127.5를 적용한 NCHW 텐서이며 출력은 512차원이다. 앱이 L2 정규화한다.
2. 추가 검출기를 쓰는 경우, 5점이 포함된 SCRFD KPS 모델만 준비한다. [변환기](../../tools/doorwatch-eval/prepare_scrfd.py)는 입력을 1×3×640×640으로 고정하고 원본 ONNX Runtime과 OpenCV CPU의 9개 출력을 대조한다. 저장소 루트에서 아래 명령을 실행한다. 가중치는 직접 준비해야 한다.

~~~sh
uv run --no-project --python 3.12 --with opencv-python-headless==4.12.0.88 --with onnx==1.17.0 --with onnxruntime==1.22.1 --with numpy==2.2.6 python -X utf8 tools/doorwatch-eval/prepare_scrfd.py ../models/input.onnx ../models/scrfd-fixed.onnx --confirm-rights
~~~

3. [점수 평가 도구](../../tools/doorwatch-eval/README.md)로 해당 검출기와 인식기의 기준을 **각각** 정하고 다른 세션에서 검증한다. [모델 팩 생성기](../../tools/doorwatch-eval/pack/README.md)에서 검출 기준은 `--confidence`, 본인 확인 기준은 `--cosine`으로 지정한다. YuNet은 0.80 고정이다. SCRFD 고지에는 사용한 모델 출처와 이용 권한 범위 및 변경 사항을 명시한다. 자격 증명이나 계약서, 촬영한 얼굴을 포함하지 않는다.
4. [기기에서 설치·비교·복귀하기](DOORWATCH.md)를 따른다. 실행 검사에서는 검은 합성 입력으로 추론한다. 호환되지 않으면 설치하지 않는다. 기존 SFace가 초기 등록 중 같은 프레임에서 본인을 확인한 경우에만 새 특징을 수집한다. SFace와 EdgeFace는 암호화 파일과 키, 벡터 차원, 인코딩 접두사가 다르다. 모델 팩 식별자는 검출기와 인식기 해시 및 기준이 담긴 매니페스트를 포함한다. 기본과 추가 등록을 교차 비교하지 않는다. 관리 잠금은 기존 SFace 또는 공통 비밀번호·기존 코드로만 해제한다.

### 확인한 범위

- PC 합성 입력에서 OpenCV 4.12와 원본 런타임의 최대 절대 출력 오차는 SCRFD-500M KPS 약 7.1×10⁻⁶, 2.5G KPS 약 1.13×10⁻⁵ 이하였다. 순서에 의존하지 않고 각 9개 텐서의 형태를 검사한다. 모델별 스트라이드 8·16·32와 위치당 두 앵커에서 점수, 박스 거리, 5점 좌표를 복원한다. 패딩과 배율을 되돌리고 중복 제거 후 기존 5점 정렬을 적용한다.
- EdgeFace 변환기의 네 합성 입력에서 원본 PyTorch와 OpenCV의 최대 절대 오차는 1.38×10⁻⁷이었다. 수치 일치도는 실제 얼굴의 오수락·미인식률을 의미하지 않는다.
- 프론트 2 실기기의 각도별 오류율, 최적 임계값, 지연과 발열은 미측정이다. 한쪽 그림자가 주요 실패 원인임을 확인하기 전까지 SSR은 적용하지 않는다.
