# Front PORTAL 설치 파일

비공개 저장소에 로그인한 뒤 [최신 릴리스](https://github.com/Z3r0c0k3/front-portal/releases/latest)에서 받으세요. Mac 앱은 Apple Silicon용이며, 배포용 Developer ID 서명과 공증이 없습니다. 직접 빌드하려면 [Mac 작업 지시서](MAC_HANDOFF.md)를 사용하세요.

| 파일 | 용도 |
| --- | --- |
| `Front-PORTAL-Windows-x64-setup.exe` | Windows x64 설치 프로그램 |
| `Front-PORTAL-macOS-arm64.zip` | 압축을 풀면 나오는 Front PORTAL.app |
| `Front-PORTAL-Android.apk` | 릴리스 전용 키로 서명한 프론트2 앱 |
| `SHA256SUMS` | 설치 파일 세 개의 SHA-256 해시 |

## 이미 개발용 APK를 설치한 프론트2

Android는 기존 앱과 서명이 다른 APK로 덮어쓸 수 없습니다. **기존 앱을 삭제하면 로컬 데이터와 페어링 정보도 사라질 수 있습니다.** 최초 설치에 사용한 Windows PC와 키를 그대로 사용하세요. USB로 프론트2를 연결한 뒤 PowerShell 7에서 저장소 루트를 열고 다음 명령을 실행하세요.

```powershell
pwsh -File tools/release/install-front2.ps1 -VerifyOnly
pwsh -File tools/release/install-front2.ps1
```

첫 명령은 설치 없이 확인만 합니다. 두 번째 명령은 최신 릴리스 APK와 해시 목록을 받아 검증하고, 필요하면 PC의 기존 Android 개발 키로 사본을 다시 서명해 `adb install -r`로 업데이트합니다. 기존 키는 PC 밖으로 전송하지 않습니다. 특정 버전은 `-Tag build-3`처럼 지정할 수 있습니다. 기존 앱의 버전이 더 높거나 서명이 맞지 않으면 중단합니다. 업데이트 후 **인프라 제어 → PC 동기화 → 허브 시작**으로 동기화를 다시 시작하세요.

릴리스 전용 키로 처음 설치한 기기는 이후에도 릴리스 APK를 직접 사용할 수 있습니다. Google 연동에 사용하는 Android OAuth 클라이언트에는 해당 설치본의 서명 지문이 등록되어 있어야 합니다. [OAuth 설정](GOOGLE_OAUTH.md)을 참고하세요.

## 자동 게시와 복구

[Build](../.github/workflows/build.yml)의 `main` 푸시 또는 수동 실행이 성공하면 [Release](../.github/workflows/release.yml)가 같은 실행의 세 결과물을 가져옵니다. 다른 브랜치와 PR은 게시하지 않습니다. 릴리스 태그는 `build-실행번호`이고 해당 빌드 커밋을 가리킵니다. Android와 동반 앱의 버전은 다를 수 있어 릴리스 설명에 각각 표시합니다. APK는 배포 단계에서 서명합니다. Actions 빌드의 서명 전 APK는 설치용이 아닙니다.

게시 전 초안에 네 파일을 업로드하고 GitHub에 저장된 각 파일의 SHA-256을 확인합니다. 실패한 경우 원인을 해결하고 원래 Build 실행 ID를 지정해 다시 게시할 수 있습니다. 이미 게시한 같은 태그는 덮어쓰지 않습니다.

```sh
gh run list --workflow build.yml --branch main --json databaseId,number,headSha,conclusion
gh workflow run release.yml --ref main -f run_id=여기에_성공한_Build의_databaseId
```

서명 키는 저장소 Actions secrets의 `FRONT_PORTAL_ANDROID_KEYSTORE`(PKCS#12의 Base64, 별칭 `front-portal`)와 `FRONT_PORTAL_ANDROID_PASSWORD`로 관리합니다. 원본 백업과 암호는 별도로 안전하게 보관하세요. 기존 키를 바꾸면 이미 설치된 앱을 같은 방식으로 업데이트하기 어렵습니다.
