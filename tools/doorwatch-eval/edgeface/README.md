# EdgeFace XS γ=0.6을 OpenCV 4.12용 ONNX로 변환하기

[Idiap 공식 모델](https://huggingface.co/Idiap/EdgeFace-XS-GAMMA/tree/735c1b59bdc798260e56f12533fddfe8a8c4c568)의 PyTorch 체크포인트를 CPU에서 변환합니다. 이 폴더에는 변환 코드만 들어 있습니다. 모델 사용 조건을 확인하고 비상업 용도에서 실행하세요. 변환에는 얼굴 사진이나 인증 정보가 필요하지 않습니다.

## Windows x64에서 재현

Python 3.12와 uv를 사용합니다. front-portal 루트에서 PowerShell로 아래 명령을 실행하세요. 새 작업 폴더를 저장소 밖에 만들고 이 폴더에서만 가상 환경을 사용합니다. 첫 단계에서 패키지와 고정 버전의 공식 모델을 받습니다.

~~~powershell
$tool = Resolve-Path .\tools\doorwatch-eval\edgeface
$work = New-Item -ItemType Directory -Path ..\doorwatch-edge-export -ErrorAction Stop
Set-Location -LiteralPath $work.FullName
uv venv --python 3.12 .venv
uv pip install --python .venv\Scripts\python.exe -r "$tool\requirements.txt"
Invoke-WebRequest -Uri 'https://huggingface.co/Idiap/EdgeFace-XS-GAMMA/resolve/735c1b59bdc798260e56f12533fddfe8a8c4c568/edgeface_xs_gamma_06.pt' -OutFile edgeface_xs_gamma_06.pt
~~~

다음 단계는 오프라인에서 실행할 수 있습니다. 변환기는 원본 SHA-256을 먼저 확인하고 가중치를 읽습니다. 결과 파일이 이미 있으면 덮어쓰지 않습니다.

~~~powershell
.\.venv\Scripts\python.exe -B "$tool\export.py" edgeface_xs_gamma_06.pt edgeface_xs_gamma_06.onnx
Get-FileHash -Algorithm SHA256 edgeface_xs_gamma_06.onnx
~~~

| 파일 | 바이트 | SHA-256 |
| --- | ---: | --- |
| edgeface_xs_gamma_06.pt | 7,170,425 | 5ae7504cd9aee0a5d52c2115fd2eb66b0985dd1730f40134b5854e0cb658ce16 |
| edgeface_xs_gamma_06.onnx | 7,243,913 | 324081fcbdc1e727d3567250eaf8d734c03a2aa1de95056a9074786f10fdbe8c |

같은 Windows x64 CPU 환경과 고정 패키지로 두 번 변환해 동일한 해시를 확인했습니다. CPU와 라이브러리 버전이 달라지면 부동소수점 연산 차이로 해시가 달라질 수 있습니다. 결과가 다르면 앱에 적용하기 전에 환경 및 수치 검증 결과를 확인하세요.

## 입출력과 검증

- 입력은 5점 정렬한 112×112 RGB 이미지입니다. 채널별 픽셀값에 (x − 127.5) / 127.5를 적용한 float32 텐서 한 장을 NCHW 순서로 넣습니다. 입력 이름은 rgb이고 크기는 [1, 3, 112, 112]입니다.
- 출력 embedding은 [1, 512] float32입니다. 코사인 비교 전에 L2 정규화합니다. 다른 모델에서 만든 등록 벡터와 임계값은 재사용하지 마세요.
- [저자 구현](https://github.com/otroshi/edgeface/tree/ba955538e06a03249ce4f6a3217a1031b44b631f/backbones)의 구조를 따라 timm의 EdgeNeXt X-Small에 체크포인트의 두 단계 선형 계층을 복원합니다. ONNX opset 17로 내보낼 때 고정 위치 인코딩을 미리 계산합니다. OpenCV가 정규화 축을 잘못 합치지 않도록 XCA에서 중복된 Expand를 제거하고 Div의 브로드캐스팅을 사용합니다.
- 변환기는 검은색, 그라데이션, 어두운 난수, 일반 난수 입력으로 원래 PyTorch 출력과 OpenCV DNN CPU 출력을 대조합니다. 최대 절대 오차가 0.0001 미만이고 코사인 유사도가 0.99999보다 클 때만 저장합니다. Windows에서 측정한 네 입력의 최대 절대 오차는 1.38×10⁻⁷, 최저 코사인 유사도는 0.99999994였습니다. 이 검사는 변환의 수치 일치도만 확인하므로 기기별 실행 속도와 본인 확인 정확도는 별도로 평가해야 합니다.

## 모델 권리와 변경 고지

EdgeFace-XS-GAMMA-06 © 2024 Anjith George, Christophe Ecabert, Hatef Otroshi Shahreza, Ketan Kotwal, Sébastien Marcel, Idiap Research Institute, Martigny, Switzerland.

[원본 가중치의 사용 조건](https://huggingface.co/Idiap/EdgeFace-XS-GAMMA#license)과 이 도구로 변환한 모델에는 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)을 적용합니다. 비상업 목적으로 공유할 때도 저자와 출처, 라이선스 링크, 위 변경 사항을 함께 표시하고 파생 모델에 같은 조건을 유지하세요.
