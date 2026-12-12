# WGNI Aware 0.2.1

[한국어](#한국어) · [English](#english) · [소스 빌드 / Build from source](#build)

Android 기기 A의 모바일 인터넷을 Wi-Fi Aware로 기기 B에 공유합니다.
Share device A’s mobile internet with device B over Wi-Fi Aware.

## 한국어

[작동 원리와 패킷 흐름도](docs/how-it-works.md)

두 기기 모두 **Android 11 이상**이고 **Wi-Fi Aware**를 지원해야 합니다. 두 기기에서 Wi-Fi 기능은 켜 두세요. 앱이 기기를 직접 찾으므로 Wi-Fi 목록에서 네트워크를 선택할 필요가 없습니다.

| 기기 | 설치할 파일 | 역할 |
| --- | --- | --- |
| **A · 인터넷 제공** | `WGNI-Aware-0.2.1-debug.apk`, [Termux](https://f-droid.org/packages/com.termux/), `wgni-aware-0.2.1.zip` | 모바일 데이터를 사용하고 Termux에서 릴레이 실행 |
| **B · 인터넷 사용** | A와 같은 `WGNI-Aware-0.2.1-debug.apk` | WGNI의 로컬 VPN을 통해 A로 트래픽 전송 |

루팅, 무선 디버깅, 별도 Gnirehtet APK는 필요 없습니다. A의 릴레이는 **64비트 ARM**용입니다. A의 Termux에서 `uname -m`을 실행했을 때 `aarch64`가 표시돼야 합니다.

### 1. 설치

[소스 빌드](#build)를 마치면 `dist/`에 APK와 ZIP이 생성됩니다. ZIP 안에도 동일한 APK가 들어 있습니다. GitHub의 **Code → Download ZIP**은 소스 코드만 담고 있습니다.

1. A와 B에서 파일 관리자로 APK를 열어 **WGNI Aware**를 설치합니다. Android가 요청하면 해당 파일 관리자에만 외부 앱 설치 권한을 부여하고 설치 후 해제하세요.
2. A에 Termux를 설치하고 다운로드 폴더에 `wgni-aware-0.2.1.zip`을 저장합니다. A의 Termux에서 아래 명령을 실행한 뒤 파일 접근 요청을 허용합니다.

```sh
test -d "$HOME/storage/downloads" || termux-setup-storage
```

3. A의 Termux 홈에 ZIP을 풉니다. 다운로드 폴더에서 릴레이를 직접 실행하면 권한 오류가 발생할 수 있습니다.

```sh
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.2.1.zip"
bash "$HOME/wgni-0.2.1/relay.sh"
```

`gnirehtet: OK`와 **릴레이 시작**이 표시되면 Termux를 그대로 둡니다. 명령 프롬프트가 돌아오지 않는 상태가 정상입니다. 같은 릴레이를 두 번 실행하지 마세요.

### 2. 기기 설정과 연결

1. 두 기기를 가까이 두고 **Wi-Fi 기능은 켠 상태**에서 기존 공유기 연결을 해제합니다. 모바일 핫스팟, Wi-Fi Direct 연결, 다른 VPN을 종료합니다.
2. **A**에서 LTE 또는 5G로 웹 페이지가 열리는지 확인합니다. **B**에서는 첫 시험 동안 모바일 데이터를 꺼서 자체 인터넷 경로를 차단합니다.
3. 두 기기에서 앱이 요청하는 권한을 허용합니다. Android 13 이상은 **주변 기기**, Android 11·12는 **정확한 위치** 권한이 필요합니다. 11·12에서는 위치 서비스도 켜세요.
4. A에서 **A · 인터넷 제공 → 제공 시작**을 누릅니다. B에서 **B · 인터넷 사용**을 선택해 A에 표시된 16자리 일회용 코드를 입력하고 **연결하기**를 누릅니다. B에서 Android의 VPN 연결 요청을 승인합니다.
5. **기기 연결됨**이 표시되면 B에서 새 HTTPS 페이지를 엽니다. 연결 제한 시간은 2분입니다. 시간이 지나면 양쪽에서 연결을 종료하고 새 코드로 시도하세요.

### 3. 종료와 재연결

양쪽 앱에서 **연결 종료**를 누르고 A의 Termux에서 **Ctrl+C**로 릴레이를 종료합니다. 다음 사용 시 A에서 아래 명령을 실행하고 새 코드를 발급하세요. 설치 과정을 반복할 필요가 없습니다.

```sh
bash "$HOME/wgni-0.2.1/relay.sh"
```

### 업데이트와 문제 해결

- **0.2.0에서 업데이트**할 때 서명이 같으면 두 기기에 APK만 덮어 설치하세요. 기존 릴레이는 그대로 쓸 수 있습니다. 중지했다면 A에서 `bash ~/wgni-0.2.0/relay.sh`를 실행하세요. 0.2.1은 B의 소켓 초기화 순서를 수정해 코드 입력 직후 끊기는 문제를 해결했습니다.
- **0.1.0에서 전환**할 때는 [구버전 정리 안내서](docs/clean-install.ko.md)를 따르세요. Termux 자체와 다른 프로젝트의 파일은 유지하세요.
- **시작 버튼이 비활성화**되면 Wi-Fi Aware 지원 여부와 위의 무선 설정을 확인하세요. A에서 모바일 데이터가 기본 인터넷 경로에서 벗어나면 앱이 연결을 종료합니다.
- **연결이 끊기면** 재시도 전에 양쪽의 [진단 문구](docs/aware-test.ko.md)를 확인하세요. `RELAY_CONNECT`이면 A의 릴레이를, `VPN_PROTECT` 또는 `VPN_START`이면 B의 VPN 상태를 점검하세요. `DATA_LOST`는 상대 기기의 오류로도 나타납니다. 16자리 코드를 타인에게 보내지 마세요.

### 연결 범위와 사용량

WGNI는 암호화된 Wi-Fi Aware 경로를 사용합니다. 일반 핫스팟을 만들거나 SSID를 방송하지 않으며, 연결에 실패해도 핫스팟으로 전환하지 않습니다. Wi-Fi Aware 탐색 신호는 감지될 수 있습니다.

B의 로컬 VPN은 IPv4 TCP·UDP를 전달합니다. 사설망, 루프백, 단편화된 IPv4 패킷과 ICMP는 지원하지 않으므로 `ping` 대신 HTTPS로 확인하세요. A의 Termux 릴레이가 외부 연결을 엽니다. **실제 모바일 데이터가 소모됩니다.** Android의 앱별 집계는 기기에 따라 달라질 수 있습니다. [실기기 시험표](docs/aware-test.ko.md)에 따라 A의 Termux와 모바일 핫스팟 및 테더링 사용량을 전송 전후로 비교하세요. 이 수치만으로 통신사 과금 방식을 판단할 수 없습니다.

## English

[How it works](docs/how-it-works.md#english) · [Packet flow diagram](docs/how-it-works.md)

Both devices need **Android 11 or later** and **Wi-Fi Aware** support. Keep Wi-Fi enabled. The app discovers the other device directly, so you can skip the Wi-Fi network list. The app interface is in Korean. The steps below give the exact button labels.

| Device | Install | Role |
| --- | --- | --- |
| **A · Provider** | `WGNI-Aware-0.2.1-debug.apk`, [Termux](https://f-droid.org/packages/com.termux/), `wgni-aware-0.2.1.zip` | Supplies mobile data and runs the relay in Termux |
| **B · Receiver** | The same `WGNI-Aware-0.2.1-debug.apk` | Routes traffic to A through WGNI’s local VPN |

No root, wireless debugging or separate Gnirehtet APK is required. A needs **64-bit ARM**. Run `uname -m` in Termux on A and check for `aarch64`.

### 1. Install

[Build from source](#build) to generate the APK and ZIP in `dist/`. The ZIP also contains the same APK. GitHub’s **Code → Download ZIP** contains only the source tree.

1. Open the APK in the file manager on **both devices** and install **WGNI Aware**. If prompted, allow installs from that file manager and revoke the permission afterward.
2. On A, install Termux and save `wgni-aware-0.2.1.zip` in Downloads. Run this command in Termux and grant file access when prompted.

```sh
test -d "$HOME/storage/downloads" || termux-setup-storage
```

3. Extract the ZIP into the Termux home directory. Running the executable directly from shared storage can cause permission errors.

```sh
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.2.1.zip"
bash "$HOME/wgni-0.2.1/relay.sh"
```

Leave Termux running after `gnirehtet: OK` and **릴레이 시작** (relay started) appear. The shell prompt stays hidden while the relay runs. Start only one instance.

### 2. Configure and connect

1. Keep the devices nearby. **Leave Wi-Fi enabled** on both and disconnect from any access point. Turn off mobile hotspots, Wi-Fi Direct connections and other VPNs.
2. On **A**, open a web page over LTE or 5G. On **B**, disable mobile data during the first test to rule out a separate internet connection.
3. Grant the requested permissions on both devices. Android 13 and later require **Nearby devices**. Android 11 and 12 require **Precise location** and Location services enabled.
4. On A select **A · 인터넷 제공** (Provider) and tap **제공 시작** (Start sharing). On B select **B · 인터넷 사용** (Receiver), enter the 16-character one-time code shown on A and tap **연결하기** (Connect). Approve the Android VPN request on B.
5. When **기기 연결됨** (Connected) appears, open a fresh HTTPS page on B. Setup times out after two minutes. If it expires, stop on both devices and try again with a new code.

### 3. Stop and reconnect

Tap **연결 종료** (Disconnect) on both devices. In Termux on A, press **Ctrl+C** to stop the relay. Next time, run the following command on A and generate a new code. You can skip installation.

```sh
bash "$HOME/wgni-0.2.1/relay.sh"
```

### Updates and troubleshooting

- **From 0.2.0**, update only the APK on both devices if it has the same signing certificate. Keep the existing relay running or restart it with `bash ~/wgni-0.2.0/relay.sh`. Version 0.2.1 fixes the socket initialization order on B that could disconnect the devices just after code entry.
- **From 0.1.0**, stop the old relay and local hotspot, disconnect the old Gnirehtet VPN and remove the old WGNI helper. Keep Termux and your other projects. The [migration guide in Korean](docs/clean-install.ko.md) covers optional cleanup.
- **If Start is disabled**, check Wi-Fi Aware support and both devices’ wireless settings. A ends the session when it loses mobile data as its default internet connection.
- **If the connection drops**, record the diagnostic line on each screen before retrying. For `RELAY_CONNECT`, check Termux on A. For `VPN_PROTECT` or `VPN_START`, check VPN authorization on B. `DATA_LOST` can result from a failure on the other device. Keep the pairing code private.

### Connectivity and data usage

WGNI uses an encrypted Wi-Fi Aware data path. It does not create a hotspot or broadcast an SSID, even if pairing fails. Wi-Fi Aware discovery signals can still be detected.

The local VPN on B forwards IPv4 TCP and UDP. Private networks, loopback, fragmented IPv4 packets and ICMP are unsupported. Test with HTTPS instead of `ping`. The relay in Termux on A opens the outbound connections. **This consumes mobile data.** Android’s accounting varies by device. Compare the Termux and Mobile Hotspot and Tethering counters on A before and after a transfer. These counters do not establish how a carrier bills traffic.

## Build

Linux x86-64에서 저장소 루트로 이동하세요. JDK 17, Android SDK 명령줄 도구, Rustup, Git, Python 3.10 이상, Bash, curl, zip, unzip이 필요합니다. `ANDROID_HOME`은 Android SDK 경로로 설정합니다.

Run from the repository root on Linux x86-64. Install JDK 17, Android SDK command-line tools, Rustup, Git, Python 3.10+, Bash, curl, zip and unzip. Set `ANDROID_HOME` to the Android SDK directory.

```sh
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.3.13750724"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724"
rustup toolchain install 1.85.1
export RUSTUP_TOOLCHAIN=1.85.1
rustup target add aarch64-linux-android
bash scripts/package.sh
(cd dist && sha256sum -c SHA256SUMS-0.2.1)
```

| 파일 / Output | 용도 / Use |
| --- | --- |
| `dist/WGNI-Aware-0.2.1-debug.apk` | A와 B에 설치 / Install on both devices |
| `dist/wgni-aware-0.2.1.zip` | A용 릴레이와 APK, 안내서, 라이선스 / Relay for A, APK, guides and licenses |
| `dist/SHA256SUMS-0.2.1` | 두 파일의 SHA-256 검증값 / SHA-256 checksums for both files |

이 빌드는 로컬 디버그 키로 서명합니다. 이미 설치된 앱을 업데이트하려면 같은 키를 사용하세요. 서명 키는 저장소에 포함되지 않습니다.

This build uses a local debug key. Android requires the same signing key for in-place updates. The signing key is excluded from this repository.

### 테스트 / Tests

```sh
./gradlew :aware:assembleDebug :aware:testDebugUnitTest :aware:lintDebug
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk
bash tests/host/run.sh
```

호스트 테스트는 검증된 Linux 릴레이로 TCP·UDP와 재연결을 검사합니다. 구버전 정리 테스트는 원본 `dist/wgni-arm64.zip`이 있을 때 실행됩니다.

Host tests verify TCP, UDP and reconnection using the checksum-verified Linux relay. Migration tests run when the original `dist/wgni-arm64.zip` is available.

### 원본 구성 요소 / Credits

- [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6) · Rust 릴레이 / Rust relay · Copyright (C) 2017 Genymobile · Apache-2.0
- [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet) · Termux 실행 방식 참고 / Reference for running the relay in Termux
