# WGNI Aware 0.2.1 · 작동 원리 / How it works

[한국어](#한국어) · [English](#english) · [구현 코드 / Source](#source) · [설치 및 설정 / Setup](../README.md)

**B에서 웹 페이지를 열면 A의 Termux 릴레이가 웹 서버에 접속합니다.** 두 기기 사이에서는 Wi-Fi Aware가 패킷을 운반하고, A에서 인터넷으로 나갈 때는 모바일 데이터를 사용합니다.

**When B opens a web page, the Termux relay on A connects to the web server.** Wi-Fi Aware carries packets between the devices. A uses mobile data to reach the internet.

```mermaid
sequenceDiagram
    participant B as B · WGNI
    participant A as A · WGNI
    participant R as A · Termux
    participant S as Web server
    Note over B,A: Wi-Fi Aware discovery
    B->>A: 0x01
    A-->>B: 0x02
    Note over B,A: Encrypted Wi-Fi Aware data path
    B->>A: TCP over link-local IPv6, port 31417
    A->>R: TCP to 127.0.0.1, port 31416
    R-->>A: 4-byte client ID
    A-->>B: 4-byte client ID
    Note over B: Android VPN / TUN
    B->>A: IPv4 packets over TCP
    A->>R: Filtered IPv4 packets
    R->>S: TCP over mobile data, port 443
    S-->>R: HTTPS response data
    R-->>A: Reconstructed IPv4 packets
    A-->>B: IPv4 packets to TUN
```

## 한국어

### 1. 같은 코드로 상대 기기 찾기

A에서 **제공 시작**을 누르면 앱은 모바일 데이터가 기본 인터넷 경로인지 확인합니다. 이때 Android의 인터넷 연결 검증을 통과한 상태여야 하며 기본 경로에 VPN이 없어야 합니다. B에서 **연결하기**를 누르면 필요한 경우 Android가 VPN 사용 승인을 요청합니다. 실제 VPN 인터페이스는 릴레이가 응답한 후에 만듭니다.

A가 생성한 16자리 일회용 코드는 두 가지 용도로 쓰입니다.

- **상대 기기 탐색** — 두 기기는 각각 `wgni-v2/` 뒤에 코드를 붙여 SHA-256 해시를 계산합니다. 해시의 첫 12바이트를 24자리 16진수로 바꾸고 앞에 `wgni-`를 붙인 값이 서비스 이름입니다. A는 이 이름의 탐색 요청에 응답하고 B는 같은 이름을 찾습니다. 코드를 잘못 입력하면 보통 탐색 단계에서 시간이 만료됩니다.
- **무선 구간 암호화** — 두 기기는 원래 코드를 Wi-Fi Aware의 공유 암호로 설정합니다. 탐색 메시지에는 코드 원문을 넣지 않습니다. 코드를 가진 기기가 연결을 시도할 수 있으므로 의도한 상대에게만 알려 주세요.

B가 A를 찾으면 한 바이트 `0x01`을 보냅니다. A는 먼저 Android에 응답 측 데이터 경로를 요청한 다음 `0x02`로 답합니다. B는 이 답을 받은 뒤 자기 쪽 경로를 요청합니다. 이 순서로 A가 준비되기 전에 B가 연결을 시작하는 상황을 줄입니다.

**일반 Wi-Fi 목록에 공유망이 생기지 않는 이유**는 두 기기가 Wi-Fi Aware로 직접 통신하기 때문입니다. WGNI는 액세스 포인트를 만들거나 SSID를 방송하지 않으며, 실패해도 핫스팟으로 전환하지 않습니다. Wi-Fi Aware 탐색 신호 자체는 감지될 수 있습니다.

### 2. 기기 간 연결과 릴레이 준비

Android가 두 기기에 링크 로컬 IPv6 주소와 사용할 네트워크 인터페이스를 알려 줍니다. 이 주소는 두 기기를 잇는 구간에서만 사용합니다.

1. A의 WGNI는 해당 Wi-Fi Aware 주소의 TCP 포트 `31417`에서 한 기기의 접속을 받습니다. 접속한 주소가 Android에서 전달받은 상대 주소와 일치하는지 검사합니다.
2. B는 `Network.bindSocket()`으로 소켓을 Wi-Fi Aware에 연결한 뒤 `VpnService.protect()`로 터널 소켓 자체를 VPN 경로에서 제외하고 A에 접속합니다. **0.2.1에서는 이 순서로 소켓을 먼저 초기화**해 0.2.0에서 보호 요청이 실패할 수 있던 문제를 고쳤습니다.
3. A의 WGNI는 같은 기기의 `127.0.0.1:31416`으로 접속합니다. 이 포트에서 Termux의 gnirehtet 릴레이가 대기합니다. 릴레이가 보낸 **4바이트 클라이언트 ID**를 A가 B에 전달합니다. 이 ID는 릴레이가 부여한 연결 번호이며 일회용 코드와 별개입니다.
4. B는 4바이트를 모두 읽은 뒤 Android의 가상 네트워크 인터페이스인 **TUN**을 엽니다. 앱은 이 인터페이스에서 나가는 IP 패킷을 읽고, 돌아온 패킷을 여기에 씁니다.

A는 ID를 보낸 직후, B는 TUN이 열린 직후에 **기기 연결됨**을 표시합니다. 이 시점까지 외부 웹 서버에 접속하는 절차는 없습니다. B의 모바일 데이터와 다른 인터넷 경로를 끈 상태에서 새 HTTPS 페이지를 열면 실제 전달 여부를 확인할 수 있습니다.

### 3. 웹 요청 한 건이 왕복하는 과정

위 그림은 B의 브라우저가 TCP 포트 443으로 HTTPS에 접속하는 예입니다.

1. **B에서 패킷 수집** — WGNI는 TUN 주소를 `10.0.0.2/32`, IPv4 기본 경로를 `0.0.0.0/0`, DNS 서버를 `8.8.8.8`, MTU를 1500바이트로 설정합니다. Android는 이 VPN을 사용하는 앱의 IPv4 패킷을 TUN으로 보냅니다.
2. **B에서 A로 전달** — B는 허용된 IPv4 패킷을 하나의 TCP 연결에 이어 보냅니다. TCP는 패킷 경계를 보존하지 않으므로 A는 각 IPv4 헤더의 전체 길이 필드를 읽어 패킷을 구분합니다. A는 패킷을 다시 검사해 로컬 릴레이에 넘깁니다.
3. **A에서 인터넷 접속** — 릴레이는 프로토콜, 출발지와 목적지의 주소·포트로 통신을 구분합니다. 새 TCP 연결이면 A에서 웹 서버로 소켓을 열고 이후 같은 연결의 데이터를 이 소켓에 전달합니다. UDP도 목적지별 통신에 맞는 소켓을 사용합니다. Wi-Fi Aware는 두 기기 사이를 암호화합니다. HTTPS를 쓰면 브라우저에서 웹 서버까지 TLS로 데이터를 보호합니다.
4. **응답 반환** — 릴레이가 응답을 B의 연결에 맞는 IPv4 패킷으로 구성합니다. A가 이를 B에 전달하면 B는 패킷을 TUN에 씁니다. Android가 응답을 원래 브라우저에 돌려줍니다.

**IPv6와 IPv4의 역할**은 구간에 따라 다릅니다. 기기 사이의 TCP 연결에는 IPv6를 쓰지만 그 안에 실어 보내는 앱 트래픽은 IPv4 TCP·UDP입니다. WGNI는 IPv4 옵션이 있는 패킷, 단편화된 패킷, ICMP와 사설망·루프백 등으로 향하는 패킷을 걸러 냅니다. 이 때문에 `ping`은 연결 시험에 적합하지 않습니다.

### 4. 모바일 데이터 집계와 연결 종료

외부 서버로 소켓을 여는 프로세스가 A의 Termux에서 실행되므로 Android에서 해당 모바일 데이터가 Termux의 앱 사용량으로 집계될 수 있습니다. WGNI는 Android의 핫스팟·테더링 서비스를 시작하지 않습니다. 기기별 집계는 [실기기 시험표](aware-test.ko.md)에 따라 같은 SIM과 기간에서 전송 전후 수치를 비교하세요. Android 사용량 화면만으로 통신사의 과금 방식을 판단할 수 없습니다.

각 기기의 연결 준비 제한 시간은 2분이며 Wi-Fi Aware 데이터 경로 요청에는 별도로 30초 제한이 있습니다. 연결 후 A가 기본 모바일 인터넷을 잃거나 B의 VPN 승인이 취소되거나 무선 경로가 끊기면 앱은 해당 연결을 정리합니다. 상대 기기에는 `DATA_LOST`처럼 후속 오류가 표시될 수 있으므로 양쪽 진단 문구를 함께 확인하세요. A의 Termux 릴레이는 별도 프로세스이므로 사용 후 **Ctrl+C**로 종료하세요.

## English

### 1. How the devices find each other

When A starts sharing, WGNI checks that Android has validated the default cellular network and that it is outside a VPN. When B taps Connect, the app requests Android VPN consent if needed. B creates the VPN interface only after the relay responds.

A generates a 16-character one-time code. The code serves two purposes.

- **Discovery** — Each device computes the SHA-256 hash of `wgni-v2/` followed by the code. It takes the first 12 bytes, encodes them as 24 hexadecimal characters and adds the prefix `wgni-`. A answers discovery requests for this service name. B actively searches for it. A mistyped code will usually cause discovery to time out.
- **Link encryption** — Both devices supply the original code as the Wi-Fi Aware passphrase. The app keeps the code out of discovery messages. Share it only with the intended peer, since anyone holding it can attempt to connect.

Once B discovers A, it sends a single byte, `0x01`. A registers its request for the responder side of the data path with Android and replies with `0x02`. Only then does B request its side. This gives A time to prepare before B initiates the connection.

**Why there is no shared network to select** — The devices communicate directly over Wi-Fi Aware. WGNI never creates an access point, broadcasts an SSID or falls back to a hotspot if discovery fails. Wi-Fi Aware discovery signals can still be detected.

### 2. From the wireless link to the relay

Android supplies link-local IPv6 addresses and identifies the network interface for the data path. These addresses are used only between the two devices.

1. WGNI on A accepts one TCP connection on port `31417` of its Wi-Fi Aware address. It checks that the connecting address matches the peer reported by Android.
2. B calls `Network.bindSocket()` to bind the socket to Wi-Fi Aware, then `VpnService.protect()` to keep the tunnel socket outside the VPN. It then connects to A. **Version 0.2.1 initializes the socket before requesting protection**, fixing a failure that could disconnect 0.2.0 just after code entry.
3. WGNI on A connects to the gnirehtet relay running in Termux on the same device at `127.0.0.1:31416`. The relay sends a **4-byte client ID**. A forwards it to B. The relay assigns this number independently of the pairing code.
4. After reading all four bytes, B opens **TUN**, Android’s virtual network interface. WGNI reads outbound IP packets from this interface and writes returning packets to it.

A displays **Connected** after sending the ID. B displays it after opening TUN. Neither step tests access to a remote server. To check internet access, disable B’s mobile data and other internet connections, then open a fresh HTTPS page on B.

### 3. One round trip to a website

The diagram above follows a browser on B making an HTTPS connection over TCP port 443.

1. **B captures packets.** WGNI sets the TUN address to `10.0.0.2/32`, the IPv4 default route to `0.0.0.0/0`, the DNS server to `8.8.8.8` and the MTU to 1,500 bytes. Android routes IPv4 packets from apps using the VPN into TUN.
2. **B sends packets to A.** B writes allowed IPv4 packets back to back on one TCP stream. TCP does not preserve packet boundaries, so A reads the Total Length field of each IPv4 header to separate packets. A checks the packets again before forwarding them to the local relay.
3. **A contacts the server.** The relay identifies each flow by protocol, source and destination addresses, and both ports. For a new TCP flow it opens a socket from A to the web server. It reuses that socket for subsequent data in the flow. UDP flows use UDP sockets. Wi-Fi Aware encrypts the link between devices. With HTTPS, TLS protects the data all the way from the browser to the web server.
4. **B receives the response.** The relay builds IPv4 packets for B’s original flow. A sends them back to B, which writes them to TUN. Android delivers the response to the browser.

**Where IPv6 and IPv4 fit** — The TCP connection between the devices uses IPv6. The app traffic it carries is IPv4 TCP or UDP. WGNI filters out packets with IPv4 options, fragments, ICMP and destinations such as private or loopback addresses. This is why `ping` is unsuitable as a connectivity test.

### 4. Mobile data accounting and shutdown

The process opening outbound sockets runs in Termux on A, so Android may attribute the mobile data to Termux. WGNI does not start Android’s hotspot or tethering service. To check the result on a particular device, compare the Termux and tethering counters on the same SIM over the same reporting period before and after a transfer. Android’s counters alone cannot establish how a carrier bills traffic.

Each device allows two minutes for setup. The Wi-Fi Aware data path request has its own 30-second timeout. The app closes the session if A loses its default cellular internet connection, B loses VPN authorization or the wireless path goes down. The peer may then report a secondary error such as `DATA_LOST`. Check both screens together. The Termux relay runs separately on A, so press **Ctrl+C** in Termux when finished.

## Source

| 0.2.1 구현 / Implementation | 역할 / Responsibility |
| --- | --- |
| [PairCode.kt](https://github.com/gys0821/wireless_gnirehtet/blob/a50033bd31327f6bdc7ba7639d91fa242b8319f0/android/aware/src/main/java/io/github/gys0821/wgni/PairCode.kt) | 코드 생성과 서비스 이름 계산 / Code generation and service name derivation |
| [AwareLink.kt](https://github.com/gys0821/wireless_gnirehtet/blob/a50033bd31327f6bdc7ba7639d91fa242b8319f0/android/aware/src/main/java/io/github/gys0821/wgni/AwareLink.kt) | 탐색, 암호화 경로, IPv6 주소 / Discovery, encrypted path and IPv6 addressing |
| [LinkService.kt](https://github.com/gys0821/wireless_gnirehtet/blob/a50033bd31327f6bdc7ba7639d91fa242b8319f0/android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt) | 모바일 연결 확인, VPN 설정과 종료 / Cellular checks, VPN configuration and cleanup |
| [Transfer.kt](https://github.com/gys0821/wireless_gnirehtet/blob/a50033bd31327f6bdc7ba7639d91fa242b8319f0/android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt) | 소켓, 패킷 검사와 양방향 전송 / Sockets, packet checks and bidirectional transfer |
| [relay.sh](https://github.com/gys0821/wireless_gnirehtet/blob/a50033bd31327f6bdc7ba7639d91fa242b8319f0/termux/relay.sh) · [gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay) | Termux 릴레이와 외부 연결 / Termux relay and outbound sockets |

[Android Wi-Fi Aware](https://developer.android.com/develop/connectivity/wifi/wifi-aware) · [Android VpnService](https://developer.android.com/reference/android/net/VpnService)
