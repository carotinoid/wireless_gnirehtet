# WGNI Aware 0.2.1 실기기 시험표

0.2.1에서 두 기기 간 연결 성공이 보고됐다. 제3 기기의 Wi-Fi 목록과 A의 모바일 데이터 항목은 별도로 확인한다. A는 모바일 데이터 제공 기기, B는 수신 기기, C는 공유에 참여하지 않는 제3의 기기다.

## 1. 일반 Wi-Fi 목록 노출 검사

두 기기의 기존 핫스팟과 Wi-Fi Direct를 끈다. C에서 일반 Wi-Fi 설정을 새로고침해 주변 네트워크를 기록한다. 각 구간에서 여러 번 새로고침한다. 시작 전에는 없던 공유망이나 숨겨진 네트워크가 WGNI 실행에 따라 나타났다가 사라지는지 비교한다. 기존 0.1을 켜서 대조할 필요가 없다.

| 구간 | C에서 새 공유망이 나타나는가 | A·B 상태 |
|---|---|---|
| 실행 전 | | |
| A가 연결 코드 표시 중 | | |
| B가 코드 입력 및 연결 중 | | |
| 인터넷 전송 중 | | |
| 잘못된 코드·연결 실패·시간 초과 | | |
| 종료 및 재시작 | | |

**합격** — 어떤 단계에서도 WGNI의 Wi-Fi 액세스 포인트가 나타나지 않는다. 미지원 기기에서는 연결이 시작되지 않는다. 다른 Wi-Fi Aware 탐색 장비가 감지할 수 있는 무선 프레임은 일반 Wi-Fi 목록과 구별한다.

## 2. 연결과 모바일 사용량

- [ ] 두 기기의 모델·OS 버전과 A의 데이터 SIM 구분, 집계 기간, 표시 단위를 기록한다. 코드와 개인 식별값은 남기지 않는다.
- [ ] B의 자체 데이터와 다른 Wi-Fi를 끈 상태에서 연결 전 외부 요청이 실패한다.
- [ ] B에 다른 코드를 넣으면 연결이 성립하지 않는다. 새 코드로 재시도한다.
- [ ] 올바른 코드로 연결한 뒤 B에서 DNS와 외부 HTTPS 요청이 성공한다. 캐시되지 않은 파일을 받아 크기와 해시를 확인한다. 실제 모바일 데이터가 소모된다.
- [ ] A의 설정에서 동일한 SIM과 기간의 **모바일 데이터** 사용량을 확인한다. 통계 갱신을 기다린 뒤 비교한다. 로컬 Wi-Fi까지 포함한 전체 트래픽은 근거로 사용하지 않는다.
- [ ] A의 모바일 데이터가 꺼지거나 릴레이가 종료되면 연결이 끊어진다. 재시작 후 같은 시험을 반복한다.

| 시험 | 전송량 | Termux 증감 | WGNI 증감 | Mobile Hotspot and Tethering 증감 | 판정 |
|---|---|---|---|---|---|
| 유휴 | | | | | |
| 최초 연결 | | | | | |
| 재연결 | | | | | |

**합격** — 앱 사용량 증가가 B의 파일 전송에 상응하고 테더링 증가량이 0이다. 배경 통신, 항목 누락, 반올림, 통계 반영 지연으로 판별할 수 없으면 보류한다. 공유망 비노출과 데이터 집계 조건을 모두 통과한 조합만 지원이 확인된 것으로 기록한다.

## 3. 코드 입력 후 끊김 진단

0.2.0의 “기기 연결이 끊어졌습니다”는 Wi-Fi Aware 종료와 소켓, VPN 입출력 오류에 공통으로 표시됐다. Termux에서 프롬프트가 돌아오지 않는 것은 프로세스가 실행 중인 정황이다. A의 앱이 릴레이에서 초기 응답 4바이트를 받았는지는 별도로 확인해야 한다.

0.2.0은 B에서 새 소켓에 곧바로 `VpnService.protect()`를 요청했다. Android의 [Socket 구현](https://github.com/LineageOS/android_libcore/blob/lineage-22.2/ojluni/src/main/java/java/net/Socket.java#L1898)은 이때 파일 디스크립터를 새로 만들지 않는다. [VpnService](https://github.com/LineageOS/android_frameworks_base/blob/lineage-22.2/core/java/android/net/VpnService.java#L269)가 초기값 −1을 넘기면 [netd](https://github.com/LineageOS/android_system_netd/blob/lineage-22.2/client/NetdClient.cpp#L99)가 거부한다. 이 경로에서는 A의 수신 포트에 접속하기 전에 B가 종료된다. 0.2.1은 [Network.bindSocket()](https://github.com/LineageOS/android_packages_modules_Connectivity/blob/lineage-22.2/framework/src/android/net/Network.java#L400)으로 먼저 소켓을 초기화한 뒤 보호를 요청한다. 보호에 실패하면 TCP 접속을 시도하지 않는다.

### 재시험

1. 기존 0.2.0 위에 양쪽 모두 0.2.1 APK를 설치한다. A에서 릴레이는 하나만 실행해 둔다. A에서 새 코드를 발급하고 B에서 연결한다.
2. B에 VPN이 표시되면 다른 인터넷 경로가 없는 상태에서 새 HTTPS 페이지를 연다.
3. 실패하면 다시 시작하기 전에 양쪽 화면에서 진단 문구를 길게 눌러 복사한다. 함께 기록할 항목은 기기 모델, Android 버전, VPN 아이콘 유무다. 16자리 연결 코드는 기록하지 않는다.

| 표시 예시 | 확인할 지점 |
|---|---|
| `AWARE_SESSION`, `DISCOVERY_ENDED` | Android의 Wi-Fi Aware 세션 또는 탐색 종료 |
| `DATA_UNAVAILABLE`, `DATA_LOST` | 두 기기 간 데이터 경로 수립 실패 또는 해제. 상대방의 오류로 해제되기도 하므로 양쪽 문구를 비교한다. |
| `A · LISTEN`, `A · ACCEPT` | A의 Wi-Fi Aware 수신 포트 준비 또는 B의 접속 대기 |
| `B · NETWORK_BIND`, `B · VPN_PROTECT`, `B · TCP_CONNECT` | 차례대로 B의 Wi-Fi Aware 소켓 초기화, VPN 보호, A로의 접속 |
| `A · RELAY_CONNECT`, `A · RELAY_ID` | A의 로컬 릴레이 접속 또는 4바이트 초기 응답 |
| `B · RECEIVE_ID`, `B · VPN_START` | A에서 보낸 초기 응답 수신 또는 B의 VPN 인터페이스 생성 |
| `PEER_READ`, `PEER_WRITE`, `RELAY_READ`, `RELAY_WRITE`, `VPN_READ`, `VPN_WRITE` | 해당 경로에서 패킷을 읽거나 쓰는 중 중단 |

진단에는 기기 역할, 실패 단계, 예외 종류와 사용 가능한 경우 시스템 오류 이름만 표시한다. 앱에서 연결 코드, 접속 주소, 예외 메시지 본문을 진단에 넣지 않는다.
