# WGNI Aware 0.4.2

[한국어](#한국어) · [English](#english) · [소스 빌드 / Build from source](#build)

Android 기기 A의 모바일 인터넷을 Wi-Fi Aware로 기기 B에 공유합니다.
Share device A’s mobile internet with device B over Wi-Fi Aware.

## 한국어

[작동 원리와 패킷 흐름도](docs/how-it-works.md)

두 기기 모두 **Android 11 이상**이고 **Wi-Fi Aware**를 지원해야 합니다. 두 기기에서 Wi-Fi 기능은 켜 두세요. 앱이 기기를 직접 찾으므로 Wi-Fi 목록에서 네트워크를 선택할 필요가 없습니다.

| 기기 | 설치할 파일 | 역할 |
| --- | --- | --- |
| **A · 인터넷 제공** | WGNI Aware 0.4.2 APK, [Termux](https://f-droid.org/packages/com.termux/), `wgni-aware-0.4.2.zip` | 모바일 데이터를 사용하고 Termux에서 릴레이 실행 |
| **B · 인터넷 사용** | A와 같은 WGNI Aware 0.4.2 APK | WGNI의 로컬 VPN을 통해 A로 트래픽 전송 |

루팅, 무선 디버깅, 별도 Gnirehtet APK는 필요 없습니다. A의 릴레이는 **64비트 ARM**용입니다. A의 Termux에서 `uname -m`을 실행했을 때 `aarch64`가 표시돼야 합니다.

### 0.4.2에서 달라진 점

**두 기기를 모두 0.4.2로 업데이트**하면 앱을 사용하지 않는 동안에도 A와 B가 Wi-Fi Aware로 서로의 응답을 확인합니다. 이 확인 신호는 외부 서버로 보내지 않습니다. **고정 코드**로 한 번 연결된 뒤 일시적으로 끊기면 B가 자동으로 [연결을 복구](#3-종료와-재연결)합니다. 별도 설정은 필요 없습니다.

처음 설치하면 일회용 코드가 선택됩니다. 앱은 마지막으로 선택한 역할과 모드를 기억합니다.

| 동작 | [일회용 코드](#일회용-코드) | [고정 코드](#고정-코드) |
| --- | --- | --- |
| A에서 시작 | **제공 시작**으로 새 코드 발급 | 코드를 저장한 뒤 **연결 허용** |
| B가 접속하기 전 | A가 최대 2분 대기 | A가 허용 중인 동안 대기 시간 제한 없음 |
| B에서 연결 | 매번 새 코드 입력 | 저장한 코드로 **연결하기** |
| B가 직접 연결을 종료하면 | 두 기기의 세션 종료 | A가 같은 코드로 다시 대기 |
| 연결 후 잠시 범위를 벗어나면 | 새 코드로 다시 연결 | A가 허용 중이면 B가 자동으로 재접속 시도 |

### 1. 설치

[소스 빌드](#build) 시 `dist/`에 `WGNI-Aware-0.4.2-debug.apk`와 ZIP이 생성됩니다. 배포용 패키지를 받은 경우 `WGNI-Aware-0.4.2-release.apk`를 사용하세요. 각 ZIP에도 해당 APK가 들어 있습니다. GitHub의 **Code → Download ZIP**은 소스 코드만 담고 있습니다.

**0.2.0~0.4.1 또는 0.5.0 시험판에서 업데이트**할 때는 두 기기의 연결과 허용을 종료한 뒤 같은 서명의 APK만 덮어 설치하세요. 0.4.2의 Android 내부 버전 번호(`versionCode`)는 8로, 0.5.0 시험판의 7보다 높습니다. 기존 릴레이, 저장한 코드와 DNS 설정을 그대로 사용하고 [기기 설정과 연결](#2-기기-설정과-연결)로 이동하세요.

1. A와 B에서 파일 관리자로 APK를 열어 **WGNI Aware**를 설치합니다. Android가 요청하면 해당 파일 관리자에만 외부 앱 설치 권한을 부여하고 설치 후 해제하세요.
2. A에 Termux를 설치하고 다운로드 폴더에 `wgni-aware-0.4.2.zip`을 저장합니다. A의 Termux에서 아래 명령을 실행한 뒤 파일 접근 요청을 허용합니다.

```sh
test -d "$HOME/storage/downloads" || termux-setup-storage
```

3. A의 Termux 홈에 ZIP을 풉니다. 다운로드 폴더에서 릴레이를 직접 실행하면 권한 오류가 발생할 수 있습니다.

```sh
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.4.2.zip"
bash "$HOME/wgni-0.4.2/relay.sh"
```

`gnirehtet: OK`와 **릴레이 시작**이 표시되면 Termux를 그대로 둡니다. 명령 프롬프트가 돌아오지 않는 상태가 정상입니다. 같은 릴레이를 두 번 실행하지 마세요.

### 2. 기기 설정과 연결

1. 두 기기를 가까이 두고 **Wi-Fi 기능은 켠 상태**에서 기존 공유기 연결을 해제합니다. 모바일 핫스팟, Wi-Fi Direct 연결, 다른 VPN을 종료합니다.
2. **A**에서 LTE 또는 5G로 웹 페이지가 열리는지 확인합니다. **B**에서는 첫 시험 동안 모바일 데이터를 꺼서 자체 인터넷 경로를 차단합니다.
3. 두 기기에서 앱이 요청하는 권한을 허용합니다. Android 13 이상은 **주변 기기**, Android 11·12는 **정확한 위치** 권한이 필요합니다. 11·12에서는 위치 서비스도 켜세요.

연결 후 앱에서 **연결 시간**과 **상대 응답**을 확인할 수 있습니다. 상대 응답은 마지막으로 상대 기기의 패킷이나 확인 신호를 받은 뒤 지난 시간입니다. 주파수 대역은 Android가 자동으로 선택합니다. Android 13 이상에서 기기가 정보를 제공하면 **실제 주파수**도 표시됩니다.

#### DNS 설정

B의 VPN에서 사용할 DNS를 바꾸려는 경우에만 설정하세요. 일회용 코드와 고정 코드에 같은 설정을 사용합니다.

1. 연결 전 B에서 **B · 인터넷 사용 → DNS 설정**을 누릅니다. 연결 중에는 변경할 수 없으므로 먼저 **연결 종료**를 누르세요.
2. 아래 항목을 선택하거나 **사용자 지정**에서 **DNS 1**에 DNS 서버의 IPv4 주소를 입력하세요. **DNS 2**는 선택 사항입니다.
3. **저장**을 누르고 원하는 코드 모드로 연결합니다. 다음 연결부터 저장한 값이 적용됩니다.

| 선택 | DNS 1 | DNS 2 |
| --- | --- | --- |
| 기본값 | `8.8.8.8` | — |
| Google | `8.8.8.8` | `8.8.4.4` |
| Cloudflare | `1.1.1.1` | `1.0.0.1` |
| Quad9 | `9.9.9.9` | `149.112.112.112` |
| AdGuard | `94.140.14.14` | `94.140.15.15` |

0부터 255까지의 십진수 네 개를 점으로 구분해 입력하세요. 각 숫자는 최대 세 자리입니다. `001.001.001.001`은 `1.1.1.1`로 저장하며, 두 칸의 주소가 같으면 한 번만 저장합니다. IPv6, 호스트 이름, 포트, URL은 지원하지 않습니다.

사설망·CGNAT 서버를 쓰려면 **A의 네트워크에서 서버에 접속할 수 있어야 합니다.** A에서 DNS를 별도로 승인할 필요는 없습니다.

WGNI는 선택한 주소만 VPN에 등록합니다. Android가 서버를 사용하는 순서는 보장되지 않습니다. Android의 비공개 DNS나 앱 자체 DNS over HTTPS(DoH) 설정에 따라 실제 질의 경로는 달라질 수 있습니다. [DNS 동작과 응답 지연 안내](docs/how-it-works.md#dns-서버-선택과-응답-확인)

#### 일회용 코드

1. 두 기기에서 **일회용 코드**를 선택합니다. A에서 **A · 인터넷 제공 → 제공 시작**을 누릅니다. B에서 **B · 인터넷 사용**을 선택해 A에 표시된 16자리 일회용 코드를 입력하고 **연결하기**를 누릅니다. B에서 Android의 VPN 연결 요청을 승인합니다.
2. **기기 연결됨**이 표시되면 B에서 새 HTTPS 페이지를 엽니다. 연결 제한 시간은 2분입니다. 시간이 지나면 양쪽에서 연결을 종료하고 새 코드로 시도하세요.

#### 고정 코드

**처음 한 번만 설정합니다.** 두 기기가 떨어져 있을 때도 미리 저장할 수 있습니다.

1. A에서 **A · 인터넷 제공 → 고정 코드 → 코드 설정**을 선택합니다. **무작위 생성**을 권장합니다. 직접 입력할 때는 영문 A–Z와 숫자 0–9 중 16자리를 사용하세요. 대소문자와 공백은 구분하지 않습니다. **저장** 후 **보기**로 코드를 확인합니다.
2. B에서 **B · 인터넷 사용 → 고정 코드 → 코드 설정**을 선택합니다. A와 같은 코드를 입력하고 **저장**합니다. **입력한 코드 표시**를 선택하면 저장 전에 값을 확인할 수 있습니다.

**연결할 때** A에서 Termux 릴레이가 실행 중인지 확인하고 **연결 허용**을 누릅니다. B가 범위 안에 들어오면 B에서 **연결하기**를 누르고 필요하면 VPN을 승인하세요. B에서 새 HTTPS 페이지를 열어 확인합니다.

**의도적으로 잠시 끊을 때** B에서만 **연결 종료**를 누릅니다. A는 같은 코드로 다시 대기합니다. 다시 쓸 때는 A에 **연결 허용 중**이 표시되면 B에서 **연결하기**를 누르세요. 수동 종료 후에는 범위 안에 들어와도 자동으로 접속하지 않습니다.

**코드 변경과 삭제** — 코드를 아는 기기 중 한 대가 접속할 수 있습니다. 기기별 등록 목록은 없습니다. 저장된 코드는 기기와 역할별로 암호화되며 앱을 닫아도 유지됩니다.

- 변경과 삭제 버튼은 대기나 연결을 종료한 후 표시됩니다. 공유한 코드를 무효화하려면 A에서 **허용 종료 → 변경 → 새 코드 입력 또는 무작위 생성 → 저장**을 선택하세요. 신뢰하는 B에서만 **변경**을 눌러 새 코드를 저장하고 A에서 다시 **연결 허용**을 누릅니다.
- **삭제**는 해당 기기에서 선택한 역할의 코드만 지웁니다. B에서 삭제해도 A의 코드는 계속 유효합니다.

### 3. 종료와 재연결

**고정 코드로 연결한 뒤 예기치 않게 끊기면** B에 **연결 복구 중**이 표시됩니다. 두 기기를 다시 가까이 두고 A의 연결 허용과 릴레이를 유지하세요. A에 **모바일 데이터 대기 중**이 표시되면 LTE·5G 인터넷이 돌아오는지 확인하세요. Wi-Fi Aware와 모바일 인터넷이 복구되면 다시 연결을 시도합니다. 성공하면 B에서 **자동 복구** 횟수와 **마지막 오류**를 확인할 수 있습니다. 진행 중이던 다운로드는 다시 시작해야 할 수 있습니다.

**복구 중 B의 VPN은 계속 켜져 있고 전송할 수 없는 패킷은 버립니다.** B 자체 인터넷을 쓰려면 앱 또는 알림에서 **연결 종료**를 누르세요. VPN 승인을 취소해도 복구가 중단됩니다.

**공유를 완전히 끝내려면** 일회용 모드에서 **연결 종료**, 고정 모드에서 A의 **허용 종료**를 누르세요. A의 종료 신호를 받으면 B도 종료합니다. 두 기기가 떨어져 있어 B가 계속 복구 중이라면 B에서도 **연결 종료**를 누르세요. A에서 다시 허용한 뒤에는 B에서 새로 연결하세요. A의 Termux 릴레이는 **Ctrl+C**로 별도 종료합니다.

기기의 절전 정책에 따라 복구가 늦어질 수 있습니다. 재부팅하거나 앱이 종료됐다면 다시 시작하세요. 릴레이가 멈췄다면 A의 Termux에서 기존 설치 폴더의 `relay.sh`를 다시 실행하세요. 0.4.2 ZIP으로 새로 설치한 경우 아래 명령을 사용합니다.

```sh
bash "$HOME/wgni-0.4.2/relay.sh"
```

### 업데이트와 문제 해결

- **구버전과 연결**하면 기존 연결 방식과 TCP 연결 유지 기능을 사용합니다. 앱 간 응답 확인과 B의 자동 복구를 쓰려면 두 기기를 모두 업데이트하세요.
- **0.1.0에서 전환**할 때는 [구버전 정리 안내서](docs/clean-install.ko.md)를 따르세요. Termux 자체와 다른 프로젝트의 파일은 유지하세요.
- **시작 버튼이 비활성화**되면 Wi-Fi Aware 지원 여부와 무선 설정을 확인하세요. 고정 모드에서는 현재 선택한 역할에 코드를 저장해야 버튼이 활성화됩니다.
- **B에서 2분 후 시간이 만료**되면 A에 **연결 허용 중**이 표시되는지, 다른 기기가 이미 연결돼 있는지, 양쪽 모두 고정 모드이고 저장한 코드가 같은지 확인하세요. 일회용 모드와 고정 모드는 코드 문자열이 같아도 서로 연결되지 않습니다.
- B에 **저장된 DNS 설정을 확인하세요** 또는 `DNS_CONFIG`가 표시되면 [DNS 설정](#dns-설정)을 열어 주소를 수정하거나 기본값을 선택하고 다시 저장하세요.
- B에서 8초 동안 일반 UDP DNS 응답이 없어 **DNS 응답 지연**이 표시돼도 연결은 유지됩니다. 응답이 오면 안내가 사라집니다. 웹 페이지도 열리지 않으면 A의 모바일 인터넷을 확인한 뒤 B에서 연결을 종료하고 다른 DNS로 바꿔 다시 연결하세요.
- **연결이 끊기면** 재시도 전에 양쪽의 [진단 문구](docs/aware-test.ko.md)를 확인하세요. `RELAY_CONNECT`이면 A의 릴레이를, `VPN_PROTECT` 또는 `VPN_START`이면 B의 VPN 상태를 점검하세요. `DATA_LOST`는 상대 기기의 오류로도 나타납니다. 16자리 코드를 타인에게 보내지 마세요.

### 연결 범위와 사용량

WGNI는 암호화된 Wi-Fi Aware 경로를 사용합니다. 일반 핫스팟을 만들거나 SSID를 방송하지 않으며, 연결에 실패해도 핫스팟으로 전환하지 않습니다. Wi-Fi Aware 탐색 신호는 감지될 수 있습니다.

B의 로컬 VPN은 IPv4 TCP·UDP를 전달합니다. 사설망과 CGNAT(Tailscale) 대역도 모든 포트를 전달하므로, 페어링한 B는 A의 릴레이가 접속할 수 있는 내부망에 접근할 수 있습니다. 루프백, 단편화된 IPv4 패킷과 ICMP는 지원하지 않으므로 `ping` 대신 HTTPS로 확인하세요. A의 Termux 릴레이가 외부 연결을 엽니다. **실제 모바일 데이터가 소모됩니다.** Android의 앱별 집계는 기기에 따라 달라질 수 있습니다. [실기기 시험표](docs/aware-test.ko.md)에 따라 A의 Termux와 모바일 핫스팟 및 테더링 사용량을 전송 전후로 비교하세요. 이 수치만으로 통신사 과금 방식을 판단할 수 없습니다.

## English

[How it works](docs/how-it-works.md#english) · [Packet flow diagram](docs/how-it-works.md)

Both devices need **Android 11 or later** and **Wi-Fi Aware** support. Keep Wi-Fi enabled. The app discovers the other device directly, so you can skip the Wi-Fi network list. The app interface is in Korean. The steps below give the exact button labels.

| Device | Install | Role |
| --- | --- | --- |
| **A · Provider** | WGNI Aware 0.4.2 APK, [Termux](https://f-droid.org/packages/com.termux/), `wgni-aware-0.4.2.zip` | Supplies mobile data and runs the relay in Termux |
| **B · Receiver** | The same WGNI Aware 0.4.2 APK as A | Routes traffic to A through WGNI’s local VPN |

No root, wireless debugging or separate Gnirehtet APK is required. A needs **64-bit ARM**. Run `uname -m` in Termux on A and check for `aarch64`.

### What’s new in 0.4.2

**Update both devices to 0.4.2** to keep the link active while idle. A and B check each other’s responses over Wi-Fi Aware without contacting an external server. After a successful **fixed code** connection, B automatically [tries to reconnect](#3-stop-and-reconnect) if the link drops. No extra setup is required.

A fresh install defaults to one-time codes. The app remembers the last role and mode you selected.

| Action | [One-time code](#one-time-code) | [Fixed code](#fixed-code) |
| --- | --- | --- |
| Start on A | Tap **제공 시작** (Start sharing) to generate a new code | Save a code and tap **연결 허용** (Allow connections) |
| While A waits for B | Up to two minutes | No idle timeout while access is enabled |
| Connect on B | Enter a new code each time | Tap **연결하기** (Connect) with the saved code |
| B disconnects manually | Both sessions end | A returns to standby with the same code |
| B temporarily goes out of range after connecting | Reconnect with a new code | B retries automatically while A continues allowing connections |

### 1. Install

[Build from source](#build) to generate `WGNI-Aware-0.4.2-debug.apk` and the ZIP in `dist/`. If you have a release package, use `WGNI-Aware-0.4.2-release.apk`. Each ZIP includes the matching APK. GitHub’s **Code → Download ZIP** contains only the source tree.

**Upgrading from 0.2.0–0.4.1 or the 0.5.0 test build?** Disconnect and stop allowing connections, then install the new APK signed with the same key over the existing app on both devices. Android’s internal `versionCode` is 8 for 0.4.2, above the test build’s 7. Keep the existing relay, saved codes and DNS settings. Go to [Configure and connect](#2-configure-and-connect).

1. Open the APK in the file manager on **both devices** and install **WGNI Aware**. If prompted, allow installs from that file manager and revoke the permission afterward.
2. On A, install Termux and save `wgni-aware-0.4.2.zip` in Downloads. Run this command in Termux and grant file access when prompted.

```sh
test -d "$HOME/storage/downloads" || termux-setup-storage
```

3. Extract the ZIP into the Termux home directory. Running the executable directly from shared storage can cause permission errors.

```sh
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.4.2.zip"
bash "$HOME/wgni-0.4.2/relay.sh"
```

Leave Termux running after `gnirehtet: OK` and **릴레이 시작** (relay started) appear. The shell prompt stays hidden while the relay runs. Start only one instance.

### 2. Configure and connect

1. Keep the devices nearby. **Leave Wi-Fi enabled** on both and disconnect from any access point. Turn off mobile hotspots, Wi-Fi Direct connections and other VPNs.
2. On **A**, open a web page over LTE or 5G. On **B**, disable mobile data during the first test to rule out a separate internet connection.
3. Grant the requested permissions on both devices. Android 13 and later require **Nearby devices**. Android 11 and 12 require **Precise location** and Location services enabled.

Once connected, the app shows **연결 시간** (Connection time) and **상대 응답** (Time since the last packet or heartbeat from the other device). Android selects the frequency band automatically. On Android 13 and later, the app also displays **실제 주파수** (Actual frequency) when the device reports it.

#### DNS settings

This optional setting controls the DNS servers for B’s VPN in both one-time and fixed code modes.

1. Before connecting, select **B · 인터넷 사용 → DNS 설정** (Receiver → DNS settings) on B. If connected, tap **연결 종료** (Disconnect) first.
2. Choose a preset below or select **사용자 지정** (Custom). Enter the DNS server’s IPv4 address in **DNS 1**. **DNS 2** is optional.
3. Tap **저장** (Save) and connect in either mode. The saved settings apply on the next connection.

| Preset | DNS 1 | DNS 2 |
| --- | --- | --- |
| 기본값 (Default) | `8.8.8.8` | — |
| Google | `8.8.8.8` | `8.8.4.4` |
| Cloudflare | `1.1.1.1` | `1.0.0.1` |
| Quad9 | `9.9.9.9` | `149.112.112.112` |
| AdGuard | `94.140.14.14` | `94.140.15.15` |

Enter four decimal numbers separated by dots, each with one to three digits (0–255). WGNI saves `001.001.001.001` as `1.1.1.1` and keeps only one copy if both fields contain the same address. IPv6, hostnames, ports and URLs are unsupported.

Private and CGNAT servers **must be reachable from A’s network**. No separate DNS approval is needed on A.

WGNI registers only your selected addresses with the VPN. Android may use the servers in either order. Android Private DNS and app-specific DNS over HTTPS (DoH) can affect which resolver handles a query. See [DNS behavior and delayed responses](docs/how-it-works.md#dns-server-selection-and-response-checks).

#### One-time code

1. Select **일회용 코드** on both devices. On A select **A · 인터넷 제공** (Provider) and tap **제공 시작** (Start sharing). On B select **B · 인터넷 사용** (Receiver), enter the 16-character one-time code shown on A and tap **연결하기** (Connect). Approve the Android VPN request on B.
2. When **기기 연결됨** (Connected) appears, open a fresh HTTPS page on B. Setup times out after two minutes. If it expires, stop on both devices and try again with a new code.

#### Fixed code

**Set up once.** You can save the code before the devices are in range.

1. On A, select **A · 인터넷 제공 → 고정 코드 → 코드 설정** (Provider → Fixed code → Set code). We recommend **무작위 생성** (Generate). For a custom code, use 16 characters from A–Z and 0–9. Spaces and letter case are ignored. Tap **저장** (Save), then **보기** (Show) to read the code.
2. On B, select **B · 인터넷 사용 → 고정 코드 → 코드 설정** (Receiver → Fixed code → Set code). Enter A’s code and tap **저장** (Save). Use **입력한 코드 표시** (Show input) to check your entry before saving.

**Connect.** Check that the Termux relay is running on A and tap **연결 허용** (Allow connections). Once B is in range, tap **연결하기** (Connect) on B. Approve the VPN if prompted and open a fresh HTTPS page on B.

**To disconnect temporarily**, tap **연결 종료** (Disconnect) on B only. A returns to standby with the same code. When A shows **연결 허용 중** (Allowing connections), tap **연결하기** on B to reconnect. After a manual disconnect, coming back into range alone does not trigger a connection.

**Change or delete a code.** One device with the code can connect at a time. There is no device allowlist. Codes are encrypted locally for each role and survive app restarts.

- The change and delete buttons appear after you stop listening or disconnect. To revoke a shared code, tap **허용 종료** (Stop allowing) on A, then **변경** (Change). Enter or generate a new code and tap **저장**. On each trusted B, tap **변경** to save the new code. Tap **연결 허용** again on A.
- **삭제** (Delete) removes only the selected local role’s code. Deleting it on B leaves the code on A valid.

### 3. Stop and reconnect

**If a fixed code connection drops unexpectedly**, B shows **연결 복구 중** (Reconnecting). Bring the devices back into range and leave the relay and access enabled on A. If A shows **모바일 데이터 대기 중** (Waiting for mobile data), check LTE or 5G service. WGNI retries once Wi-Fi Aware and cellular internet are available again. Once reconnected, B shows **자동 복구** (Recovery count) and **마지막 오류** (Last error). You may need to restart interrupted downloads.

**B keeps the VPN active during recovery and drops packets it cannot forward.** To use B’s own internet connection, tap **연결 종료** in the app or notification. Revoking VPN permission also cancels recovery.

**To end sharing**, tap **연결 종료** in one-time mode or **허용 종료** (Stop allowing) on A in fixed mode. B disconnects when it receives A’s stop signal. If the devices are out of range and B keeps retrying, tap **연결 종료** on B as well. After re-enabling access on A, start a new connection from B. Stop the relay separately with **Ctrl+C** in Termux on A.

Device power saving can delay recovery. Start sharing again after a reboot or if Android stops the app. If the relay stops, run `relay.sh` again in the original installation folder on A. For a fresh 0.4.2 ZIP installation, use the following command.

```sh
bash "$HOME/wgni-0.4.2/relay.sh"
```

### Updates and troubleshooting

- **When paired with an older version**, WGNI uses the original protocol with TCP keepalive. Update both devices for app-level heartbeat checks and automatic recovery on B.
- **From 0.1.0**, stop the old relay and local hotspot, disconnect the old Gnirehtet VPN and remove the old WGNI helper. Keep Termux and your other projects. The [migration guide in Korean](docs/clean-install.ko.md) covers optional cleanup.
- **If Start is disabled**, check Wi-Fi Aware support and the wireless settings. Fixed mode also requires a saved code for the selected role.
- **If B times out after two minutes**, check whether A shows **연결 허용 중**, whether another device is connected and whether both devices are in fixed mode with the same saved code. Different modes cannot connect even if the code text matches.
- If B displays **저장된 DNS 설정을 확인하세요** (Check saved DNS settings) or `DNS_CONFIG`, open [DNS settings](#dns-settings), correct the addresses or select the default, then save again.
- B displays **DNS 응답 지연** (Delayed DNS response) after eight seconds without a reply to a standard UDP DNS query. B stays connected and the notice clears when a reply arrives. If web pages also fail to load, check A’s mobile internet. On B, disconnect, select a different resolver and reconnect.
- **If the connection drops**, record the diagnostic line on each screen before retrying. For `RELAY_CONNECT`, check Termux on A. For `VPN_PROTECT` or `VPN_START`, check VPN authorization on B. `DATA_LOST` can result from a failure on the other device. Keep the pairing code private.

### Connectivity and data usage

WGNI uses an encrypted Wi-Fi Aware data path. It does not create a hotspot or broadcast an SSID, even if pairing fails. Wi-Fi Aware discovery signals can still be detected.

The local VPN on B forwards IPv4 TCP and UDP. Private and CGNAT (Tailscale) destinations are forwarded on every port, so a paired B can reach any internal host that A’s relay can reach. Loopback, fragmented IPv4 packets and ICMP remain unsupported. Test with HTTPS instead of `ping`. The relay in Termux on A opens the outbound connections. **This consumes mobile data.** Android’s accounting varies by device. Compare the Termux and Mobile Hotspot and Tethering counters on A before and after a transfer. These counters do not establish how a carrier bills traffic.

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
(cd dist && sha256sum -c SHA256SUMS-0.4.2)
```

| 파일 / Output | 용도 / Use |
| --- | --- |
| `dist/WGNI-Aware-0.4.2-debug.apk` | A와 B에 설치 / Install on both devices |
| `dist/wgni-aware-0.4.2.zip` | A용 릴레이와 APK, 안내서, 라이선스 / Relay for A, APK, guides and licenses |
| `dist/SHA256SUMS-0.4.2` | 두 파일의 SHA-256 검증값 / SHA-256 checksums for both files |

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
