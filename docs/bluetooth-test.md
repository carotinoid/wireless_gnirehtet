# WGNI 0.5.0 · 블루투스 실기기 테스트

[설치와 릴레이 실행](../README.md#install-or-update) · [English checklist](#english-checklist) · [전송 원리](how-it-works.md#bluetooth-setup)

## 준비

1. Android 11 이상인 두 기기에 `test/bluetooth-0.5.0`에서 빌드한 동일한 APK를 설치합니다. 버전은 0.5.0(11)입니다. 첫 화면에서 **무선 통신 방식** 항목이 보이는지 확인합니다. 기존 설정과 기록을 유지하려면 이전 설치본과 서명 키가 같아야 합니다.
2. **A · 제공 기기**에서 LTE 또는 5G로 웹 페이지를 열어 보고 Termux에서 `bash "$HOME/wgni-0.5.0/relay.sh"`를 실행합니다. **B · 수신 기기**의 모바일 데이터와 다른 VPN을 끕니다. 블루투스 시험 중에는 양쪽의 Wi-Fi를 끕니다.
3. 두 기기를 가까이 두고 블루투스를 켭니다. Android 12 이상에서는 요청 시 근처 기기 권한을 허용합니다. 두 기기에서 같은 통신 방식과 같은 종류의 코드를 선택합니다.

## 연결 방식별 확인

| 무선 통신 방식 | 연결 절차와 기대 결과 |
| --- | --- |
| 블루투스 클래식 | Android 설정에서 A와 B를 먼저 페어링합니다. A에서 공유를 시작한 뒤 B에서 코드를 입력하고 **연결**을 누릅니다. VPN 요청을 승인하고 목록에서 A를 선택합니다. 연결 후 **로그 → 진단**에서 RFCOMM을 확인합니다. |
| 장거리 블루투스 LE | 두 기기 모두 LE Coded PHY와 확장 광고를 지원해야 합니다. Android 11의 B에서는 정확한 위치 권한과 위치 기능을 켭니다. A에서 공유를 시작하고 B에서 같은 코드로 연결합니다. 상대 기기를 확인하고 페어링을 승인합니다. B의 진단에서 LE L2CAP CoC와 송수신 양방향 LE Coded PHY 확인 문구를 확인합니다. |
| Wi-Fi Aware | 공유를 종료하고 양쪽의 Wi-Fi를 켠 뒤 액세스 포인트 연결을 해제합니다. [기존 테스트 절차](aware-test.md)로 연결과 복구를 확인합니다. |

장거리 모드는 S=8을 요청합니다. Android에서 확인되는 값은 송수신 PHY 종류입니다. 양방향 LE Coded를 확인할 수 없으면 연결을 중단하며, 다른 통신 방식으로 자동 전환하지 않습니다. 가까이에서 먼저 연결한 뒤 거리를 늘리며 확인하세요. 통신 거리와 속도는 기기와 환경에 따라 달라집니다.

## 진단과 기록

- **인터넷과 트래픽** · B에서 새 HTTPS 페이지를 열고 양쪽 **로그 → 진단**의 송수신량과 최근 응답을 확인합니다. **인터넷 검사**를 승인하면 Google의 `connectivitycheck.gstatic.com`에 HTTPS 요청을 한 번 보냅니다. Google에 공인 IP가 보이며 데이터 요금이 발생할 수 있습니다. A는 모바일 데이터, B는 WGNI VPN 경로를 사용합니다.
- **DNS** · 일반 UDP 53 질의에서 응답이 8초 이상 지연되면 B의 진단과 기록에 경고가 나타나는지 확인합니다. 정상 응답 뒤 회복 기록도 확인합니다. 암호화된 DNS를 쓰는 앱의 질의는 이 통계에 포함되지 않습니다.
- **복구와 종료** · [고정 코드](../README.md#fixed-code)로 연결하고 B의 블루투스를 잠시 껐다 켭니다. 같은 세션이 유지되면 B가 재연결하고 트래픽이 재개되는지 확인합니다. A에서 공유를 끝내면 B의 VPN도 종료되어야 합니다. 일회용 코드는 연결이 끊긴 뒤 새로 발급합니다. [타이머 릴레이](../README.md#sharing-timer)에서도 만료 시 종료되는지 확인합니다.
- **오류와 개인정보** · 서로 다른 코드로는 연결이 완료되지 않아야 합니다. 검색 시간 초과나 연결 실패가 발생할 수 있습니다. **로그 → 기록**에서 최초 오류와 통신 방식을 양쪽에서 비교합니다. **내보내기** 파일에 코드, PIN, 기기 주소, 패킷 내용이 없는지 확인합니다. 이전 0.5.0의 기록에는 Wi-Fi Aware가 표시됩니다.

## English checklist

1. Install the same test-branch build on both devices and [start the relay on A](../README.md#install-or-update). Keep A on cellular data, disable B’s mobile data and turn off Wi-Fi for both Bluetooth tests.
2. Follow [Connect the devices](../README.md#connect-the-devices) for each method. Check RFCOMM for Classic and LE L2CAP CoC for Long Range in **Log → Diagnostics**. B should show the initial bidirectional LE Coded check. S=8 is a preference. Test first at close range, then increase distance.
3. Open a new HTTPS page on B. Compare traffic, DNS and peer activity. Optionally approve [Check internet](../README.md#connection-log) on each device. Verify that a mismatched code prevents access.
4. In fixed mode, toggle Bluetooth on B and check reconnection to the same session. Test a deliberate stop and timer expiry separately. Compare **Log → History** on both devices and verify that the exported text includes the method and omits secrets and device addresses.
5. Repeat the [Wi-Fi Aware tests](aware-test.md) with Wi-Fi enabled. Record device models, Android versions, method, distance and any error codes for each run.
