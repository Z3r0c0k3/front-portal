# DoorWatch 모델 팩 만들기

PC에 준비한 ONNX 파일을 토스 프론트용 `.dwmodel` 하나로 묶습니다. Python 3.10 이상에서 표준 라이브러리만 사용합니다. 모델 다운로드, 변환, 실행, 전송은 하지 않습니다. 아래 명령은 `front-portal` 저장소 루트에서 실행하세요.

## 먼저 확인할 사항

- [Idiap의 EdgeFace-XS-GAMMA 0.6](https://huggingface.co/Idiap/EdgeFace-XS-GAMMA) 가중치에는 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)이 적용됩니다. 비영리 이용 조건을 확인한 경우에만 `--noncommercial`을 지정하세요. 팩에는 저작자와 출처, 라이선스, ONNX 변환 사실을 기록합니다. 추가로 바꾼 부분이나 기존 고지 사항은 `--notice`에 포함하세요. 변환본을 공유할 때도 같은 라이선스를 유지해야 합니다.
- SCRFD를 사용하려면 실제 가중치의 출처와 허가 범위를 따로 확인하세요. [InsightFace의 공개 사전 학습 가중치](https://github.com/deepinsight/insightface#license)는 **비영리 연구용**입니다. 코드에 적용되는 MIT 조건만으로 일상적인 홈 허브 운영이나 재배포 권한이 생기지 않습니다. 해당 용도의 권한이 확인되지 않으면 기본 YuNet 구성을 사용하세요.
- 각 모델은 외부 데이터 파일이 필요 없는 단일 ONNX로 준비하세요. 팩 생성기는 모델 형상, 정확도, 실행 호환성, 이용 권한을 검증하지 않습니다. 사용 권한이 있고 출처를 신뢰할 수 있는 파일만 사용하세요.
- 아래 수치는 문법 예시입니다. [평가 도구](../README.md)로 해당 모델과 촬영 환경에 맞는 임계값을 검증하세요. 얼굴 사진, 등록 정보, 계정 정보, 계약서 원문을 팩에 넣지 마세요. 모델과 결과물은 저장소 및 동기화 폴더 밖의 로컬 디스크에 보관하세요.

## 기본 구성으로 만들기

앱에 포함된 YuNet 검출기를 사용합니다. 검출 신뢰도는 0.8로 고정합니다. `--cosine`은 본인 확인에 쓸 코사인 유사도 임계값입니다.

~~~sh
python -X utf8 tools/doorwatch-eval/pack/create_pack.py --edgeface ../models/edgeface-xs.onnx --cosine 0.50 --noncommercial --output ../models/edgeface-yunet.dwmodel
~~~

## 권한이 확인된 SCRFD 추가하기

모델에 맞게 `scrfd-500m-kps` 또는 `scrfd-2.5g-kps`를 지정하세요. 검출 신뢰도 `--confidence`와 `--cosine`은 각각 0.01 이상 0.99 이하입니다. `--scrfd-rights`는 해당 용도의 권한을 이미 확보했음을 확인하는 옵션입니다. 가중치의 출처, 저작자, 이용 조건 및 필요한 고지를 UTF-8 텍스트로 준비해 `--notice`로 지정하세요. 이 파일의 내용은 팩에 그대로 들어갑니다.

~~~sh
python -X utf8 tools/doorwatch-eval/pack/create_pack.py --edgeface ../models/edgeface-xs.onnx --cosine 0.50 --noncommercial --detector scrfd-500m-kps --scrfd ../models/scrfd.onnx --confidence 0.80 --notice ../models/notice.txt --scrfd-rights --output ../models/edgeface-scrfd.dwmodel
~~~

## 결과 확인

출력 폴더는 미리 준비하세요. 기존 파일을 덮어쓰지 않습니다. 성공하면 터미널에 **팩 전체의 SHA-256**을 출력합니다. 기기에서 설치하기 전에 PC에 표시된 64자리와 대조하세요. 다르면 설치를 중단하세요. 해시 일치는 두 파일의 내용이 같다는 확인에만 사용합니다.

팩은 하위 폴더가 없는 ZIP입니다. `manifest.json`에는 형식 버전 1과 모델 이름, 임계값, 각 가중치 파일의 SHA-256을 기록합니다. `edgeface-xs.onnx`와 선택한 경우의 `scrfd.onnx`는 각각 최대 16 MiB이며 `NOTICE.txt`는 기본 문구와 추가 고지문을 합쳐 최대 16 KiB입니다.

합성 바이트만으로 포장 규칙을 확인할 수 있습니다.

~~~sh
python -B -X utf8 -m unittest discover -s tools/doorwatch-eval/pack -v
~~~
