# QR 화면 미러링

PC 화면에 뜬 QR 코드를 휴대폰으로 스캔하면 안드로이드 화면이 PC에 미러링됩니다.
(Android 11+ 무선 디버깅의 QR 페어링 + [scrcpy](https://github.com/Genymobile/scrcpy))

## 준비 (최초 1회)

1. **Python 패키지**
   ```bash
   pip install -r requirements.txt
   ```
2. **adb + scrcpy 설치** (scrcpy 배포판에 adb가 함께 들어 있습니다)
   - Windows: https://github.com/Genymobile/scrcpy/releases 에서 zip을 받아 압축을 풀고 PATH에 추가하세요 (또는 `winget install Genymobile.scrcpy`)
   - macOS: `brew install scrcpy android-platform-tools`
   - Linux: `sudo apt install scrcpy adb` (scrcpy 2.x 권장)
3. **휴대폰 개발자 옵션 켜기**: 설정 > 휴대전화 정보 > 소프트웨어 정보 > *빌드번호* 7번 탭
4. Windows는 tkinter가 기본 포함되어 있습니다. Linux에서 창이 안 뜨면 `sudo apt install python3-tk` 를 설치하세요 (없어도 터미널에 QR이 나옵니다).

## 사용법

```bash
python qr_mirror.py
```

1. QR 코드 창이 뜹니다.
2. 휴대폰: **설정 > 개발자 옵션 > 무선 디버깅** 켜기 → **QR 코드로 기기 페어링** → 스캔
3. 자동으로 페어링·연결된 뒤 미러링 창이 열립니다.

PC와 휴대폰은 **같은 Wi-Fi**에 있어야 합니다.

### 옵션

| 옵션 | 설명 |
|---|---|
| `--no-gui` | 창 대신 터미널에 QR 출력 |
| `--timeout 300` | 스캔 대기 시간(초) |
| `--no-scrcpy` | 연결만 하고 미러링은 하지 않음 |
| `-- <scrcpy 옵션>` | scrcpy에 그대로 전달. 예: `python qr_mirror.py -- --max-size 1024 --turn-screen-off` |

## 문제 해결

- **"휴대폰을 찾지 못했습니다"**: 같은 Wi-Fi인지, 공유기의 AP 격리(게스트 네트워크) 설정이 꺼져 있는지 확인하세요. Windows 방화벽에서 Python의 개인 네트워크 접근을 허용해야 합니다 (mDNS, UDP 5353).
- **연결 포트를 못 찾을 때**: 무선 디버깅 화면에 표시된 `IP 주소 및 포트`로 `adb connect IP:포트` 후 `scrcpy` 를 실행하세요.
- 한 번 페어링한 PC는 다음부터 QR 없이 `adb connect IP:포트` 로 연결할 수 있습니다.
- iPhone은 지원하지 않습니다 (iOS는 외부 프로그램의 화면 캡처를 허용하지 않아, AirPlay 수신 프로그램을 써야 합니다).
