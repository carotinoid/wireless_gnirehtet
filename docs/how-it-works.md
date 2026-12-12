# WGNI Aware 0.4.1 · 작동 원리 / How it works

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

0.4.0부터 B에서 [VPN의 DNS 서버](#dns-서버-선택과-응답-확인)를 선택할 수 있습니다. 0.4.1에서는 사설망과 CGNAT의 DNS 서버도 지원합니다. 두 코드 모드 모두 기존 Wi-Fi Aware 연결 절차와 Termux 릴레이를 사용합니다.

**0.3.0에서 추가된 고정 코드 모드**에서는 저장과 연결 허용을 따로 제어합니다. 코드를 한 번 저장해 두면 B가 접속할 때마다 A에서 새 코드를 만들 필요가 없습니다. A가 **연결 허용**을 켜야 다른 기기가 접속할 수 있습니다. [고정 코드 설정](../README.md#고정-코드) · [대기와 재접속](#대기와-재접속)

### 1. 같은 코드로 상대 기기 찾기

A에서 일회용 모드의 **제공 시작** 또는 고정 모드의 **연결 허용**을 누르면 앱은 모바일 데이터가 기본 인터넷 경로인지 확인합니다. 이때 Android의 인터넷 연결 검증을 통과한 상태여야 하며 기본 경로에 VPN이 없어야 합니다. B에서 **연결하기**를 누르면 필요한 경우 Android가 VPN 사용 승인을 요청합니다. 실제 VPN 인터페이스는 릴레이가 응답한 후에 만듭니다.

일회용 모드에서는 A가 제공을 시작할 때마다 무작위 코드를 생성합니다. 고정 모드에서는 두 기기가 각자 저장한 코드를 사용합니다. 두 모드 모두 16자리 코드로 다음 두 작업을 수행합니다.

- **상대 기기 탐색** — 두 기기는 일회용 모드에서 `wgni-v2/`, 고정 모드에서 `wgni-fixed-v1/` 뒤에 코드를 붙여 SHA-256 해시를 계산합니다. 모드가 다르면 같은 코드를 입력해도 서로 다른 서비스를 찾습니다. 해시의 첫 12바이트를 24자리 16진수로 바꾸고 앞에 `wgni-`를 붙인 값이 서비스 이름입니다. A는 이 이름의 탐색 요청에 응답하고 B는 같은 이름을 찾습니다. 코드를 잘못 입력하면 보통 탐색 단계에서 시간이 만료됩니다.
- **무선 구간 암호화** — 두 기기는 입력에서 공백을 빼고 영문을 대문자로 바꾼 코드를 Wi-Fi Aware의 공유 암호로 설정합니다. 탐색 메시지에는 코드 원문을 넣지 않습니다. 코드를 가진 기기가 연결을 시도할 수 있으므로 의도한 상대에게만 알려 주세요.

앱은 Android Keystore가 관리하는 키로 고정 코드를 AES-GCM 방식으로 암호화합니다. 제공용과 접속용 코드는 백업에서 제외된 디렉터리의 서로 다른 파일에 저장합니다. 일회용 코드는 파일에 저장하지 않습니다. 같은 코드를 반복해서 사용하면 같은 탐색 이름이 만들어집니다. 추측하기 어려운 무작위 코드를 권장합니다. 기기의 신원을 별도로 등록하지 않으므로 유출된 경우 A에서 허용을 종료하고 코드를 바꾸세요.

B가 A를 찾으면 한 바이트 `0x01`을 보냅니다. A는 먼저 Android에 응답 측 데이터 경로를 요청한 다음 `0x02`로 답합니다. B는 이 답을 받은 뒤 자기 쪽 경로를 요청합니다. 이 순서로 A가 준비되기 전에 B가 연결을 시작하는 상황을 줄입니다.

**일반 Wi-Fi 목록에 공유망이 생기지 않는 이유**는 두 기기가 Wi-Fi Aware로 직접 통신하기 때문입니다. WGNI는 액세스 포인트를 만들거나 SSID를 방송하지 않으며, 실패해도 핫스팟으로 전환하지 않습니다. Wi-Fi Aware 탐색 신호 자체는 감지될 수 있습니다.

### 2. 기기 간 연결과 릴레이 준비

Android가 두 기기에 링크 로컬 IPv6 주소와 사용할 네트워크 인터페이스를 알려 줍니다. 이 주소는 두 기기를 잇는 구간에서만 사용합니다.

1. A의 WGNI는 해당 Wi-Fi Aware 주소의 TCP 포트 `31417`에서 한 기기의 접속을 받습니다. 접속한 주소가 Android에서 전달받은 상대 주소와 일치하는지 검사합니다.
2. B는 `Network.bindSocket()`으로 소켓을 Wi-Fi Aware에 연결한 뒤 `VpnService.protect()`로 터널 소켓 자체를 VPN 경로에서 제외하고 A에 접속합니다. **0.2.1에서는 이 순서로 소켓을 먼저 초기화**해 0.2.0에서 보호 요청이 실패할 수 있던 문제를 고쳤습니다.
3. A의 WGNI는 같은 기기의 `127.0.0.1:31416`으로 접속합니다. 이 포트에서 Termux의 gnirehtet 릴레이가 대기합니다. 릴레이가 보낸 **4바이트 클라이언트 ID**를 A가 B에 전달합니다. 이 ID는 릴레이가 부여한 연결 번호이며 연결 코드와 별개입니다.
4. B는 4바이트를 모두 읽은 뒤 Android의 가상 네트워크 인터페이스인 **TUN**을 엽니다. 앱은 이 인터페이스에서 나가는 IP 패킷을 읽고, 돌아온 패킷을 여기에 씁니다.

A는 ID를 보낸 직후, B는 TUN이 열린 직후에 **기기 연결됨**을 표시합니다. 이 시점까지 외부 웹 서버에 접속하는 절차는 없습니다. B의 모바일 데이터와 다른 인터넷 경로를 끈 상태에서 새 HTTPS 페이지를 열면 실제 전달 여부를 확인할 수 있습니다.

### DNS 서버 선택과 응답 확인

연결을 시작하기 전 B에서 **DNS 설정**을 열어 목록에서 서버를 고르거나 **사용자 지정**으로 IPv4 주소를 한두 개 입력한 뒤 **저장**합니다. 연결 중에는 변경할 수 없습니다. [선택 가능한 서버와 입력 방법](../README.md#dns-설정)

B는 각 숫자를 십진수로 읽고 앞자리의 0과 중복 주소를 제거해 저장합니다. VPN을 만들 때 `VpnService.Builder.addDnsServer()`로 저장된 주소를 각각 등록합니다. 기본값은 `8.8.8.8` 한 개입니다. 다른 서버를 선택하면 선택한 주소만 등록하며 Android에서 각 질의에 사용할 서버를 결정합니다. 저장된 주소가 잘못되면 B의 **연결하기** 버튼이 비활성화되거나 연결 시작 단계에서 `DNS_CONFIG` 오류가 표시됩니다. DNS를 다시 설정하고 연결하세요.

**사설망(RFC 1918) 및 CGNAT(`100.64.0.0/10`)** 서버를 쓰려면 두 기기를 모두 0.4.1로 업데이트하세요. A의 네트워크에서 서버에 도달할 수 있어야 합니다. B는 이 대역에서 선택한 서버의 UDP·TCP 53번 포트로만 패킷을 보냅니다. A는 연결할 때 B의 서버 목록을 받지 않습니다. A는 연결된 기기에서 이 대역으로 보낸 패킷 중 목적지가 UDP·TCP 53번 포트인 경우만 허용합니다. 별도의 DNS 승인은 필요 없습니다.

`0.0.0.0/8`, 루프백(`127.0.0.0/8`), 링크 로컬(`169.254.0.0/16`), 첫 숫자가 224 이상인 주소는 사용할 수 없습니다. B의 TUN 주소 `10.0.0.2`와 gnirehtet이 A의 루프백으로 변환하는 `10.0.2.2`도 제외합니다. 0.4.0에서 제외했던 문서·시험용 주소 대역도 입력할 수 있지만 주소를 저장할 때 서버 응답을 검사하지는 않습니다.

일반 DNS 질의는 다른 IPv4 패킷과 같은 경로로 A의 릴레이에 전달되고, 릴레이가 해당 서버의 UDP 또는 TCP 53번 포트로 보냅니다. Wi-Fi Aware의 암호화는 A와 B 사이에 적용됩니다. 서버 주소를 지정하는 것만으로 외부 DNS 통신이 암호화되지는 않습니다. Android의 비공개 DNS나 앱 자체 DNS over HTTPS(DoH)를 사용하면 질의 경로가 달라질 수 있습니다.

B가 선택한 DNS 서버의 UDP 53번 포트로 질의를 보낸 뒤 8초 동안 선택한 서버 중 어느 곳에서도 응답을 받지 못하면 **DNS 응답 지연**을 표시합니다. 선택한 서버 중 한 곳에서 응답이 오면 안내가 사라집니다. 도메인별 조회 성공 여부는 판정하지 않습니다. WGNI는 연결과 DNS 설정을 유지합니다. 별도 시험 질의를 보내거나 도메인 이름을 수집하지 않습니다. 이 안내는 TCP나 암호화된 DNS의 상태까지 판정하지 않습니다.

### 3. 웹 요청 한 건이 왕복하는 과정

위 그림은 B의 브라우저가 TCP 포트 443으로 HTTPS에 접속하는 예입니다.

1. **B에서 패킷 수집** — WGNI는 TUN 주소를 `10.0.0.2/32`, IPv4 기본 경로를 `0.0.0.0/0`, MTU를 1500바이트로 설정합니다. Android는 이 VPN을 사용하는 앱의 IPv4 패킷을 TUN으로 보냅니다.
2. **B에서 A로 전달** — B는 허용된 IPv4 패킷을 하나의 TCP 연결에 이어 보냅니다. TCP는 패킷 경계를 보존하지 않으므로 A는 각 IPv4 헤더의 전체 길이 필드를 읽어 패킷을 구분합니다. A는 패킷을 다시 검사해 로컬 릴레이에 넘깁니다.
3. **A에서 인터넷 접속** — 릴레이는 프로토콜, 출발지와 목적지의 주소·포트로 통신을 구분합니다. 새 TCP 연결이면 A에서 웹 서버로 소켓을 열고 이후 같은 연결의 데이터를 이 소켓에 전달합니다. UDP도 목적지별 통신에 맞는 소켓을 사용합니다. Wi-Fi Aware는 두 기기 사이를 암호화합니다. HTTPS를 쓰면 브라우저에서 웹 서버까지 TLS로 데이터를 보호합니다.
4. **응답 반환** — 릴레이가 응답을 B의 연결에 맞는 IPv4 패킷으로 구성합니다. A가 이를 B에 전달하면 B는 패킷을 TUN에 씁니다. Android가 응답을 원래 브라우저에 돌려줍니다.

**IPv6와 IPv4의 역할**은 구간에 따라 다릅니다. 기기 사이의 TCP 연결에는 IPv6를 쓰지만 그 안에 실어 보내는 앱 트래픽은 IPv4 TCP·UDP입니다. WGNI는 IPv4 옵션이 있는 패킷, 단편화된 패킷, ICMP, 루프백 트래픽과 위의 DNS 예외를 벗어나는 사설망·CGNAT 트래픽을 걸러 냅니다. 이 때문에 `ping`은 연결 시험에 적합하지 않습니다.

### 4. 모바일 데이터 집계

외부 서버로 소켓을 여는 프로세스가 A의 Termux에서 실행되므로 Android에서 해당 모바일 데이터가 Termux의 앱 사용량으로 집계될 수 있습니다. WGNI는 Android의 핫스팟·테더링 서비스를 시작하지 않습니다. 기기별 집계는 [실기기 시험표](aware-test.ko.md)에 따라 같은 SIM과 기간에서 전송 전후 수치를 비교하세요. Android 사용량 화면만으로 통신사의 과금 방식을 판단할 수 없습니다.

### 대기와 재접속

**일회용 코드**는 양쪽의 연결 준비 시간이 각각 2분입니다. 연결이 끝나면 A에서 새 코드를 발급합니다. **고정 코드**는 A의 허용 상태를 유지하면서 한 번에 한 대의 B를 받습니다.

| 사용자 동작 | 앱의 처리 |
| --- | --- |
| 두 기기에서 **고정 코드 → 코드 설정 → 저장** | A는 **무작위 생성** 또는 직접 입력으로 16자리를 설정합니다. B에 같은 코드를 저장합니다. 두 기기가 아직 서로를 찾을 필요는 없습니다. |
| A에서 릴레이 실행 후 **연결 허용** | 포그라운드 서비스가 Wi-Fi Aware 탐색 요청에 응답하며 모바일 인터넷 상태를 감시합니다. 상대를 기다리는 동안에는 시간 제한이 없습니다. |
| B에서 **연결하기** | B가 탐색을 시작합니다. A가 상대를 선택하고 데이터 경로를 요청하면 A 쪽 연결 준비 타이머도 시작됩니다. |
| B에서 **연결 종료** 또는 범위 이탈 | A가 연결 종료를 감지하면 소켓과 탐색 세션을 닫습니다. 모바일 인터넷과 Wi-Fi Aware를 계속 사용할 수 있으면 같은 코드로 다시 대기합니다. B에서 다시 **연결하기**를 누르면 새 연결을 만듭니다. |
| A에서 **허용 종료** | 현재 연결과 예약된 재시작을 모두 취소합니다. 코드는 남습니다. A에서 다시 허용하기 전까지 B는 접속할 수 없습니다. |

**연결 시간과 재시도** — 고정 모드에서 B는 연결 시도당 최대 2분을 기다립니다. B가 A를 찾아 `0x01`을 보낸 뒤 5초 안에 `0x02`를 받지 못하면 남은 시간 안에서 다시 탐색합니다. A가 상대를 선택한 뒤에는 연결 준비에 최대 2분을 허용합니다. Wi-Fi Aware 데이터 경로 요청 자체에는 두 모드 모두 30초 제한이 있습니다.

정상 연결이 끝나면 A는 1초 뒤 다시 대기를 시작합니다. 연결을 설정하는 중 복구 가능한 실패가 반복되면 재시도 간격은 최대 30초까지 늘어납니다. A가 기본 모바일 인터넷을 잃으면 허용이 끝납니다. 재부팅 후에도 A에서 직접 **연결 허용**을 눌러야 합니다.

**코드를 교체하려면** A에서 **허용 종료 → 변경 → 저장** 순으로 새 코드를 설정하고 신뢰하는 B에만 같은 값을 저장하세요. **삭제**는 해당 기기의 선택한 역할에만 적용됩니다. B에서 삭제해도 A가 허용하는 코드는 바뀌지 않습니다.

연결 장애가 발생하면 양쪽의 진단 문구를 비교하세요. 예를 들어 B의 VPN이 종료되면 A에서는 `DATA_LOST`가 표시되거나 다시 대기할 수 있습니다. A의 Termux 릴레이는 별도 프로세스이므로 공유를 완전히 끝낼 때 **Ctrl+C**로 종료하세요.

## English

Starting in 0.4.0, B can [choose DNS servers for the VPN](#dns-server-selection-and-response-checks). Version 0.4.1 adds private and CGNAT resolvers. Both code modes use the existing Wi-Fi Aware handshake and Termux relay.

**Fixed code mode**, introduced in 0.3.0, separates saving a code from allowing connections. Once both devices save a code, A can accept future sessions without generating another one. A must explicitly enable **연결 허용** (Allow connections) before B can join. [Fixed code setup](../README.md#fixed-code) · [Standby and reconnection](#standby-and-reconnection)

### 1. How the devices find each other

On A, tap **제공 시작** (Start sharing) in one-time mode or **연결 허용** (Allow connections) in fixed mode. WGNI checks that Android has validated the default cellular network and that it is outside a VPN. When B taps Connect, the app requests Android VPN consent if needed. B creates the VPN interface only after the relay responds.

In one-time mode, A generates a random code each time sharing starts. In fixed mode, each device reads its own saved code. Both modes use the 16-character code for two purposes.

- **Discovery** — Each device hashes a mode-specific prefix followed by the code with SHA-256. The prefix is `wgni-v2/` for one-time codes and `wgni-fixed-v1/` for fixed codes. The same code in different modes produces different service names. Each device takes the first 12 bytes of the hash, encodes them as 24 hexadecimal characters and adds the prefix `wgni-`. A answers discovery requests for this service name. B actively searches for it. A mistyped code will usually cause discovery to time out.
- **Link encryption** — Both devices remove spaces and convert letters to uppercase before supplying the code as the Wi-Fi Aware passphrase. The app keeps the code out of discovery messages. Share it only with the intended peer, since anyone holding it can attempt to connect.

Fixed codes are encrypted separately for each role using AES-GCM with an Android Keystore key. Provider and receiver codes go into separate files excluded from backups. The app never saves one-time codes to disk. Reusing the code also reuses the discovery name. Choose a randomly generated code. Access relies on knowing the code, without a device identity check. If it leaks, stop allowing connections on A and change the code.

Once B discovers A, it sends a single byte, `0x01`. A registers its request for the responder side of the data path with Android and replies with `0x02`. Only then does B request its side. This gives A time to prepare before B initiates the connection.

**Why there is no shared network to select** — The devices communicate directly over Wi-Fi Aware. WGNI never creates an access point, broadcasts an SSID or falls back to a hotspot if discovery fails. Wi-Fi Aware discovery signals can still be detected.

### 2. From the wireless link to the relay

Android supplies link-local IPv6 addresses and identifies the network interface for the data path. These addresses are used only between the two devices.

1. WGNI on A accepts one TCP connection on port `31417` of its Wi-Fi Aware address. It checks that the connecting address matches the peer reported by Android.
2. B calls `Network.bindSocket()` to bind the socket to Wi-Fi Aware, then `VpnService.protect()` to keep the tunnel socket outside the VPN. It then connects to A. **Version 0.2.1 initializes the socket before requesting protection**, fixing a failure that could disconnect 0.2.0 just after code entry.
3. WGNI on A connects to the gnirehtet relay running in Termux on the same device at `127.0.0.1:31416`. The relay sends a **4-byte client ID**. A forwards it to B. The relay assigns this number independently of the pairing code.
4. After reading all four bytes, B opens **TUN**, Android’s virtual network interface. WGNI reads outbound IP packets from this interface and writes returning packets to it.

A displays **Connected** after sending the ID. B displays it after opening TUN. Neither step tests access to a remote server. To check internet access, disable B’s mobile data and other internet connections, then open a fresh HTTPS page on B.

### DNS server selection and response checks

Before connecting on B, open **DNS 설정** (DNS settings), choose a preset or enter one or two IPv4 addresses under **사용자 지정** (Custom), then tap **저장** (Save). Settings are read-only during a session. See [available servers and input rules](../README.md#dns-settings).

B reads each octet as decimal, strips leading zeros and saves duplicate addresses only once. When B creates the VPN, it calls `VpnService.Builder.addDnsServer()` for each saved address. The default is `8.8.8.8` alone. If you choose other servers, WGNI registers only those addresses. Android chooses which server to query and in what order. Invalid saved addresses disable **연결하기** (Connect) on B or trigger `DNS_CONFIG` at startup. Save a valid selection and reconnect.

**Private (RFC 1918) and CGNAT (`100.64.0.0/10`) resolvers** require 0.4.1 on both devices and a route to the server from A’s network. For these ranges, B forwards traffic only to UDP or TCP port 53 on the selected servers. The handshake does not send the server list to A. A checks the protocol and destination port on packets from the paired peer, allowing only UDP or TCP port 53 in those ranges. No separate DNS approval is needed on A.

WGNI excludes `0.0.0.0/8`, loopback (`127.0.0.0/8`), link-local (`169.254.0.0/16`) and addresses whose first octet is 224 or higher. It also excludes B’s TUN address `10.0.0.2` and `10.0.2.2`, which gnirehtet maps to A’s loopback. Version 0.4.1 also accepts documentation and test address ranges excluded in 0.4.0. Saving an address does not verify server reachability.

Standard DNS queries follow the same path as other IPv4 packets. A’s relay forwards them to the selected server on UDP or TCP port 53. Wi-Fi Aware encrypts the link between A and B. Choosing an address alone does not encrypt DNS traffic beyond A. Android Private DNS and apps using DNS over HTTPS (DoH) may handle queries differently.

If B sends a standard UDP port 53 query to a configured server and observes no DNS response from the configured servers for eight seconds, it displays **DNS 응답 지연** (Delayed DNS response). A reply from either server clears the notice, even if an individual lookup failed. WGNI keeps the connection open without switching resolvers, sending test queries or collecting domain names. This notice does not assess TCP or encrypted DNS.

### 3. One round trip to a website

The diagram above follows a browser on B making an HTTPS connection over TCP port 443.

1. **B captures packets.** WGNI sets the TUN address to `10.0.0.2/32`, the IPv4 default route to `0.0.0.0/0` and the MTU to 1,500 bytes. Android routes IPv4 packets from apps using the VPN into TUN.
2. **B sends packets to A.** B writes allowed IPv4 packets back to back on one TCP stream. TCP does not preserve packet boundaries, so A reads the Total Length field of each IPv4 header to separate packets. A checks the packets again before forwarding them to the local relay.
3. **A contacts the server.** The relay identifies each flow by protocol, source and destination addresses, and both ports. For a new TCP flow it opens a socket from A to the web server. It reuses that socket for subsequent data in the flow. UDP flows use UDP sockets. Wi-Fi Aware encrypts the link between devices. With HTTPS, TLS protects the data all the way from the browser to the web server.
4. **B receives the response.** The relay builds IPv4 packets for B’s original flow. A sends them back to B, which writes them to TUN. Android delivers the response to the browser.

**Where IPv6 and IPv4 fit** — The TCP connection between the devices uses IPv6. The app traffic it carries is IPv4 TCP or UDP. WGNI filters out packets with IPv4 options, fragments, ICMP, loopback traffic and private or CGNAT traffic outside the DNS exception above. This is why `ping` is unsuitable as a connectivity test.

### 4. Mobile data accounting

The process opening outbound sockets runs in Termux on A, so Android may attribute the mobile data to Termux. WGNI does not start Android’s hotspot or tethering service. To check the result on a particular device, compare the Termux and tethering counters on the same SIM over the same reporting period before and after a transfer. The [device test checklist in Korean](aware-test.ko.md) includes a table for recording results. Android’s counters alone cannot establish how a carrier bills traffic.

### Standby and reconnection

**One-time mode** allows each device two minutes for setup. When a session ends, A generates a new code for the next one. **Fixed mode** keeps A available for one receiver at a time.

| User action | What the app does |
| --- | --- |
| On both devices, choose **고정 코드 → 코드 설정 → 저장** (Fixed code → Set code → Save) | On A, tap **무작위 생성** (Generate) or enter 16 characters. Save the same code on B. Neither device needs to discover the other yet. |
| Start the relay and tap **연결 허용** (Allow connections) on A | The foreground service responds to Wi-Fi Aware discovery requests and monitors cellular internet. There is no idle timeout while waiting for a peer. |
| Tap **연결하기** (Connect) on B | B begins discovery. A starts its own setup timer once it selects a peer and requests the data path. |
| Tap **연결 종료** (Disconnect) on B or leave radio range | When A detects disconnection, it closes the sockets and discovery session. If cellular internet and Wi-Fi Aware remain available, A returns to standby with the same code. Tap Connect on B to start a new session. |
| Tap **허용 종료** (Stop allowing) on A | A ends the current connection and cancels scheduled retries. The code stays saved. B can join again only after A allows connections. |

**Timeouts and retries.** In fixed mode, B has two minutes per connection attempt. After discovering A and sending `0x01`, B waits five seconds for `0x02`. If it receives no reply, it restarts discovery within the original deadline. A has up to two minutes to complete setup after selecting a peer. The Wi-Fi Aware data path request itself has a 30-second timeout in both modes.

After an established session ends, A waits one second before restarting discovery. Repeated recoverable setup failures increase the delay to a maximum of 30 seconds. A stops allowing connections if it loses its default cellular internet connection. After rebooting, tap **연결 허용** on A to resume sharing.

**To rotate the code**, tap **허용 종료** (Stop allowing) on A, then **변경** (Change). Set a new code, tap **저장** (Save) and update only trusted receivers. **삭제** (Delete) affects only the selected role on that device. Deleting B’s copy leaves A’s code unchanged.

If something goes wrong, check both screens. For example, if B’s VPN stops, A may report `DATA_LOST` or return to standby. The Termux relay runs separately on A, so press **Ctrl+C** when you are finished sharing.

## Source

아래 파일 링크는 [소스 저장소](https://github.com/gys0821/wireless_gnirehtet)에서 열립니다. 배포 ZIP에는 소스 파일이 없습니다.

Open the file links in the [source repository](https://github.com/gys0821/wireless_gnirehtet). The release ZIP omits the source tree.

| 구현 / Implementation | 역할 / Responsibility |
| --- | --- |
| [MainActivity.kt](../android/aware/src/main/java/io/github/gys0821/wgni/MainActivity.kt) · [CodeDialogs.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodeDialogs.kt) | 역할과 모드 선택, 코드 설정과 삭제 / Role and mode selection, code setup and deletion |
| [DnsDialog.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsDialog.kt) · [DnsSettings.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsSettings.kt) | DNS 서버 선택, 주소 검사와 저장 / DNS selection, validation and storage |
| [DnsMonitor.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsMonitor.kt) | UDP DNS 응답 지연 안내 / Delayed UDP DNS response notice |
| [FixedCodes.kt](../android/aware/src/main/java/io/github/gys0821/wgni/FixedCodes.kt) | 역할별 암호화 저장 / Encrypted storage for each role |
| [PairCode.kt](../android/aware/src/main/java/io/github/gys0821/wgni/PairCode.kt) | 코드 생성과 서비스 이름 계산 / Code generation and service name derivation |
| [AwareLink.kt](../android/aware/src/main/java/io/github/gys0821/wgni/AwareLink.kt) | 탐색과 재탐색, 암호화 경로 / Discovery, rediscovery and encrypted data path |
| [LinkService.kt](../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt) | 대기와 재시도, VPN 설정과 종료 / Standby, retries, VPN setup and cleanup |
| [Transfer.kt](../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt) | 소켓, 패킷 검사와 양방향 전송 / Sockets, packet checks and bidirectional transfer |
| [relay.sh](../termux/relay.sh) · [gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay) | Termux 릴레이와 외부 연결 / Termux relay and outbound sockets |

[Android Wi-Fi Aware](https://developer.android.com/develop/connectivity/wifi/wifi-aware) · [Android VpnService](https://developer.android.com/reference/android/net/VpnService) · [addDnsServer](https://developer.android.com/reference/android/net/VpnService.Builder#addDnsServer(java.net.InetAddress))
