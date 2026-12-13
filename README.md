# WGNI Aware 0.4.2

**WGNI Aware**는 일반 모바일 핫스팟이나 SSID 방송 없이 **Wi-Fi Aware**를 통해 Android 기기 A의 모바일 인터넷(LTE/5G)을 기기 B에 공유하는 도구입니다.

루팅, 무선 디버깅, 별도의 Gnirehtet APK 설치가 필요 없으며, 암호화된 기기 간 직접 통신과 로컬 VPN을 통해 안정적으로 네트워크를 공유합니다.

---

## 주요 기능

- **핫스팟 없는 직접 연결 (Wi-Fi Aware)**: 일반 Wi-Fi 목록에 공유망(SSID)을 노출하지 않으며, 연결에 실패해도 핫스팟으로 전환하지 않습니다.
- **일회용 코드 & 고정 코드 모드**: 매번 새로 발급받는 일회용 코드와 기기별 암호화 저장(Android Keystore, AES-GCM) 후 반복 사용할 수 있는 고정 코드를 모두 지원합니다.
- **유휴 연결 유지 및 자동 복구 (0.4.2)**: 외부 서버 없이 두 기기가 직접 `PING`/`PONG`으로 응답을 확인하며, 고정 코드 연결 중 범위를 벗어나거나 일시적으로 끊기면 기기 B가 VPN을 유지한 채 자동으로 재접속합니다.
- **내부망(사설망·CGNAT) 지원**: IPv4 TCP·UDP 트래픽뿐만 아니라 사설망(RFC 1918) 및 CGNAT(Tailscale 등) 대역의 모든 포트를 전달하므로, 기기 A가 접속할 수 있는 내부망에 기기 B도 접근할 수 있습니다.
- **유연한 DNS 설정**: 기본값(`8.8.8.8`), Google, Cloudflare, Quad9, AdGuard 프리셋은 물론 사용자 지정 IPv4 및 사설망 DNS를 지원하며, UDP DNS 응답이 8초 이상 지연되면 안내를 표시합니다.

---

## 요구 사항

두 기기 모두 **Android 11 이상**이며 **Wi-Fi Aware**를 지원해야 합니다. 기기 A는 **64비트 ARM(`aarch64`)** 환경이어야 합니다.

| 기기 | 역할 | 설치할 항목 |
| --- | --- | --- |
| **A · 인터넷 제공** | 모바일 데이터 공급 및 Termux 릴레이 실행 | `WGNI-Aware-0.4.2.apk`, [Termux](https://f-droid.org/packages/com.termux/), `wgni-aware-0.4.2.zip` |
| **B · 인터넷 사용** | 로컬 VPN(TUN)을 통해 A로 트래픽 전송 | A와 동일한 `WGNI-Aware-0.4.2.apk` |

---

## 작동 원리

기기 B에서 웹 페이지를 열면 기기 A의 Termux 릴레이가 대신 외부 서버에 접속합니다. 두 기기 사이는 Wi-Fi Aware가 패킷을 운반하고, 외부 인터넷 통신은 기기 A의 모바일 데이터를 사용합니다.

```mermaid
sequenceDiagram
    participant B as B · WGNI (VPN)
    participant A as A · WGNI
    participant R as A · Termux 릴레이
    participant S as 외부 서버

    Note over B,A: 1. Wi-Fi Aware 탐색 및 암호화 경로 수립
    B->>A: 탐색 요청 (01 01)
    A-->>B: 준비 완료 (02 01)
    B->>A: 링크 로컬 IPv6 TCP 연결 (포트 31417)
    A-->>B: 프로토콜 표식 및 8바이트 세션 ID
    B->>A: 세션 수락

    Note over A,R: 2. 로컬 릴레이 및 TUN 준비
    A->>R: 127.0.0.1:31416 접속
    R-->>A: 4바이트 클라이언트 ID
    A-->>B: 4바이트 클라이언트 ID 전달 (B에서 TUN 생성)

    Note over B,S: 3. IPv4 패킷 중계
    B->>A: IPv4 TCP/UDP 패킷 (TCP 스트림)
    A->>R: 패킷 분리 및 검증 후 전달
    R->>S: 모바일 데이터로 외부 소켓 통신
    S-->>R: 응답 수신
    R-->>A: IPv4 패킷 재구성
    A-->>B: 패킷 전달 → B의 TUN 인터페이스에 기록

```

### 1. 기기 탐색과 암호화

두 기기는 16자리 코드를 기반으로 모드별 접두어(`wgni-v2/` 또는 `wgni-fixed-v1/`)를 붙여 SHA-256 해시를 계산하고, 이를 Wi-Fi Aware 탐색 서비스 이름으로 사용합니다. 동시에 코드 자체를 Wi-Fi Aware 공유 암호(Passphrase)로 설정해 기기 간 무선 구간을 암호화합니다.

### 2. 터널 수립과 패킷 전달

* **기기 간 구간**: Android가 할당한 링크 로컬 IPv6 주소의 TCP 포트 `31417`로 연결합니다. 기기 B는 터널 소켓을 `Network.bindSocket()`으로 Wi-Fi Aware에 묶고 `VpnService.protect()`로 VPN 루프에서 제외합니다.
* **릴레이 및 TUN**: 기기 A가 내부 `127.0.0.1:31416`의 `gnirehtet` 릴레이에서 받은 4바이트 클라이언트 ID를 B에 넘기면, B는 가상 인터페이스(TUN, `10.0.0.2/32`, MTU 1500)를 엽니다.
* **트래픽 처리**: B의 IPv4 TCP·UDP 패킷은 단일 TCP 스트림으로 A에 전달되고, A가 헤더 길이로 패킷을 분리해 릴레이로 넘깁니다. 릴레이가 외부 서버와 통신한 응답은 다시 IPv4 패킷으로 조립되어 B의 앱으로 돌아옵니다. *(루프백, 단편화된 IPv4 패킷, ICMP는 필터링되므로 `ping`은 지원하지 않습니다.)*

### 3. 유휴 연결 유지와 자동 복구

* 양쪽 모두 0.4.2일 때 20초간 수신 데이터가 없으면 `PING`/`PONG`을 교환하며, 10초 간격으로 3회 연속 응답이 없으면 `HEARTBEAT` 장애로 판정합니다.
* 고정 코드로 연결된 상태에서 예기치 않게 끊기면 B는 기존 TUN과 DNS 설정을 유지한 채 지수 백오프(1→2→4→8→15→30초)로 자동 재접속을 시도합니다. A가 **허용 종료**를 누르거나 세션 ID가 변경되면 복구를 중단합니다.

---

## 설치 방법

> **업데이트 안내**: `0.2.0~0.4.1` 또는 `0.5.0` 시험판 사용자는 기존 연결/허용을 종료한 뒤 같은 서명의 0.4.2 APK만 덮어 설치하면 기존 릴레이, 저장된 코드, DNS 설정을 그대로 유지할 수 있습니다. (`0.1.0` 사용자는 [구버전 정리 안내서](https://www.google.com/search?q=docs/clean-install.ko.md)를 참고하세요.)

1. **APK 설치 (기기 A, B 공통)**
파일 관리자에서 `WGNI-Aware-0.4.2-release.apk` (또는 직접 빌드한 `debug.apk`)를 열어 설치합니다.
2. **Termux 저장소 접근 허용 (기기 A)**
Termux를 설치하고 다운로드 폴더에 `wgni-aware-0.4.2.zip`을 저장한 뒤, Termux에서 아래 명령을 실행해 권한을 허용합니다.
```sh
test -d "$HOME/storage/downloads" || termux-setup-storage

```


3. **릴레이 압축 해제 및 실행 (기기 A)**
권한 오류를 방지하기 위해 반드시 Termux 홈 디렉터리(`$HOME`)에 압축을 풀고 실행합니다.
```sh
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.4.2.zip"
bash "$HOME/wgni-0.4.2/relay.sh"

```


`gnirehtet: OK`와 **릴레이 시작**이 표시되면 Termux 창을 그대로 유지합니다. (프롬프트가 돌아오지 않는 상태가 정상이며, 릴레이는 하나만 실행하세요.)

---

## 사용 방법

### 사전 준비

1. 두 기기를 가까이 두고 **Wi-Fi는 켠 상태**에서 기존 공유기 연결, 모바일 핫스팟, Wi-Fi Direct, 다른 VPN을 모두 해제합니다.
2. **기기 A**에서 LTE/5G 인터넷이 정상 작동하는지 확인합니다. **기기 B**는 첫 테스트 시 모바일 데이터를 꺼두어 자체 인터넷 경로를 차단합니다.
3. 앱이 요청하는 권한을 허용합니다. (Android 13 이상: **주변 기기** / Android 11·12: **정확한 위치** 및 위치 서비스 켜기)

### 연결 모드 선택

| 구분 | 일회용 코드 | 고정 코드 |
| --- | --- | --- |
| **A에서 시작** | **제공 시작**으로 새 16자리 코드 발급 | 16자리 코드 저장 후 **연결 허용** |
| **대기 시간** | 최대 2분 | 허용 중인 동안 제한 없음 |
| **B에서 연결** | 매번 새 코드 입력 후 **연결하기** | 저장된 코드로 **연결하기** |
| **B가 수동 종료 시** | 양쪽 세션 모두 종료 | A는 같은 코드로 다시 대기 |
| **일시 끊김 / 범위 이탈** | 새 코드로 다시 연결 | A가 허용 중이면 B가 **자동 복구** |

* **일회용 코드**: 양쪽에서 **일회용 코드** 선택 → A에서 **제공 시작** → B에 16자리 코드 입력 후 **연결하기** 및 VPN 승인.
* **고정 코드**: 양쪽에서 **고정 코드 → 코드 설정**으로 동일한 16자리 코드(무작위 생성 권장)를 미리 저장 → A에서 **연결 허용** → B에서 **연결하기** 및 VPN 승인.
* **종료**: 일회용 모드는 **연결 종료**, 고정 모드는 A에서 **허용 종료**를 누릅니다. Termux 릴레이는 `Ctrl+C`로 별도 종료합니다.

### DNS 설정 (선택 사항)

연결 전 기기 B의 **B · 인터넷 사용 → DNS 설정**에서 프리셋(Google, Cloudflare, Quad9, AdGuard) 또는 사용자 지정 IPv4 주소(최대 2개)를 저장할 수 있습니다. 사설망·CGNAT DNS는 기기 A의 네트워크에서 도달 가능해야 합니다.

---

## 주의 사항 및 문제 해결

* **데이터 소모 및 테스트**: 기기 A의 Termux 릴레이가 외부 소켓을 열므로 **실제 모바일 데이터가 소모**됩니다. `ping`은 지원하지 않으므로 연결 확인은 B에서 새 HTTPS 페이지를 열어 테스트하세요.
* **주요 진단 코드**:
* `RELAY_CONNECT` / `RELAY_ID`: 기기 A의 Termux 릴레이 실행 상태 확인
* `VPN_PROTECT` / `VPN_START`: 기기 B의 VPN 승인 상태 확인
* `DNS_CONFIG`: 기기 B의 DNS 설정에서 유효한 IPv4 주소로 재저장
* `HEARTBEAT`: 3회 연속 무응답 (절전 모드, 화면 꺼짐, 기기 거리 확인)
* `DATA_LOST`: 무선 경로 해제 또는 상대 기기의 오류로 인한 종료



---

## 소스 빌드

Linux x86-64 환경에서 JDK 17, Android SDK CLI 도구, Rustup, Git, Python 3.10+, Bash, `curl`, `zip`, `unzip`이 필요합니다.

```sh
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.3.13750724"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724"
rustup toolchain install 1.85.1
export RUSTUP_TOOLCHAIN=1.85.1
rustup target add aarch64-linux-android

bash scripts/package.sh
(cd dist && sha256sum -c SHA256SUMS-0.4.2)

```

빌드가 완료되면 `dist/` 디렉터리에 APK, 릴레이 패키지 ZIP, SHA-256 체크섬 파일이 생성됩니다.

또는 github action을 사용하여 빌드할 수 있습니다.

---

## 크레딧

* [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6) — Rust 릴레이 (Apache-2.0)
* [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet) — Termux 릴레이 실행 방식 참고

```

```