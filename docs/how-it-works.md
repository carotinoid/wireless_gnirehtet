# WGNI Aware 0.4.4 · How it works / 工作原理

[English](#english) · [简体中文](#简体中文) · [Source / 源码](#source) · [Setup / 安装与设置](../README.md)

**When B opens a web page, the Termux relay on A connects to the web server.** Wi-Fi Aware carries packets between the devices. A uses mobile data to reach the internet.

**B 打开网页时，A 上的 Termux 中继会连接到网站服务器。** 两台设备通过 Wi-Fi Aware 传输数据包。A 访问互联网会消耗移动数据流量。

```mermaid
sequenceDiagram
    participant B as B · WGNI
    participant A as A · WGNI
    participant R as A · Termux
    participant S as Web server<br/>网站服务器
    Note over B,A: Wi-Fi Aware discovery<br/>Wi-Fi Aware 服务发现
    B->>A: Request / 请求 (01 01)
    A-->>B: Ready / 就绪 (02 01)
    Note over B,A: Encrypted Wi-Fi Aware data path<br/>Wi-Fi Aware 加密数据通道
    B->>A: TCP over link-local IPv6, port 31417<br/>通过链路本地 IPv6 连接 TCP 端口 31417
    A-->>B: Protocol marker and session ID<br/>协议标识和会话 ID
    B->>A: Accept session / 接受会话
    A->>R: TCP to 127.0.0.1, port 31416<br/>通过 TCP 连接 127.0.0.1 的 31416 端口
    R-->>A: 4-byte client ID<br/>4 字节客户端 ID
    A-->>B: 4-byte client ID<br/>4 字节客户端 ID
    Note over B: Android VPN / TUN
    B->>A: IPv4 packets over TCP<br/>通过 TCP 发送 IPv4 数据包
    A->>R: Filtered IPv4 packets<br/>过滤后的 IPv4 数据包
    R->>S: TCP over mobile data, port 443<br/>通过移动网络连接 TCP 端口 443
    S-->>R: HTTPS response data<br/>HTTPS 响应数据
    R-->>A: Reconstructed IPv4 packets<br/>重新构造的 IPv4 数据包
    A-->>B: IPv4 packets to TUN<br/>送往 TUN 的 IPv4 数据包
    opt Idle link / 链路空闲时
        B->>A: PING
        A-->>B: PONG
    end
```

## English

The diagram shows **0.4.4 on both devices**. WGNI [checks idle connections](#idle-link-checks) in both modes and [automatically retries](#standby-and-reconnection) after an unexpected disconnection in fixed mode. The [sharing timer](#sharing-timer) adds a local control connection on A. B’s [DNS settings](#dns-server-selection-and-response-checks) still apply.

**Fixed code mode**, introduced in 0.3.0, separates saving a code from allowing connections. Once both devices save a code, A can accept future sessions without generating another one. Tap **Allow connections** on A before B can join. [Fixed code setup](../README.md#fixed-code) · [Standby and reconnection](#standby-and-reconnection)

### 1. How the devices find each other

On A, tap **Start sharing** in one-time mode or **Allow connections** in fixed mode. WGNI checks that Android has validated the default cellular network and that it is outside a VPN. When you tap **Connect** on B, the app requests Android VPN consent if needed. B creates the VPN interface only after the relay responds.

In one-time mode, A generates a random code each time sharing starts. In fixed mode, each device reads its own saved code. Both modes use the 16-character code for two purposes.

- **Discovery.** Each device hashes a mode-specific prefix followed by the code with SHA-256. The prefix is `wgni-v2/` for one-time codes and `wgni-fixed-v1/` for fixed codes. The same code in different modes produces different service names. Each device takes the first 12 bytes of the hash, encodes them as 24 hexadecimal characters and adds the prefix `wgni-`. A answers discovery requests for this service name. B actively searches for it. A mistyped code will usually cause discovery to time out.
- **Link encryption.** Both devices remove spaces and convert letters to uppercase before supplying the code as the Wi-Fi Aware passphrase. The app keeps the code out of discovery messages. Share it only with the intended peer, since anyone holding it can attempt to connect.

Fixed codes are encrypted separately for each role using AES-GCM with an Android Keystore key. Provider and receiver codes go into separate files excluded from backups. The app never saves one-time codes to disk. Reusing the code also reuses the discovery name. Choose a randomly generated code. Access relies on knowing the code, without a device identity check. If it leaks, stop allowing connections on A and change the code.

A advertises its protocol version in the discovery service information. With 0.4.2 or later on both devices, B sends `01 01`. A registers its request for the responder side of the data path with Android and replies with `02 01`. Only then does B request its side. A pair that includes an older version uses the original one-byte request `01` and reply `02`. All values are hexadecimal.

**Why you can skip the Wi-Fi list.** The devices communicate directly over Wi-Fi Aware. WGNI never creates an access point, broadcasts an SSID or falls back to a hotspot if discovery fails. Wi-Fi Aware discovery signals can still be detected.

### 2. From the wireless link to the relay

Android supplies link-local IPv6 addresses and identifies the network interface for the data path. These addresses are used only between the two devices. Android selects the frequency band. On Android 13 and later, WGNI displays the actual frequency when the system reports channel information.

1. WGNI on A accepts one TCP connection on port `31417` of its Wi-Fi Aware address. It checks that the connecting address matches the peer reported by Android.
2. B calls `Network.bindSocket()` to bind the socket to Wi-Fi Aware, then `VpnService.protect()` to keep the tunnel socket outside the VPN. It then connects to A. Since 0.2.1, WGNI **initializes the socket before requesting protection**. This fixes a failure in 0.2.0 that could disconnect B just after code entry.
3. With 0.4.2 or later on both devices, A sends a protocol marker and an **8-byte session ID** over the encrypted link. During automatic recovery in fixed mode, B accepts only the ID from its previous connection. A waits for B’s acceptance before proceeding. This step is skipped with older peers.
4. A connects to the gnirehtet relay running in Termux on the same device at `127.0.0.1:31416`. The relay sends a **4-byte client ID**. A forwards it to B. The relay assigns this number independently of the pairing code and session ID.
5. After reading all four bytes, B opens **TUN**, Android’s virtual network interface. During recovery it reuses the existing interface. WGNI reads outbound IP packets from TUN and writes returning packets to it.

A displays **Connected** after sending the client ID. B displays it when TUN is ready. Neither step tests access to a remote server. To check internet access, disable B’s mobile data and other internet connections, then open a fresh HTTPS page on B. See the [device test checklist](aware-test.md#english) for more checks.

### DNS server selection and response checks

Before connecting on B, open **DNS settings**, choose a preset or enter one or two IPv4 addresses under **Custom**, then tap **Save**. Settings are read-only during a session. See [available servers and input rules](../README.md#dns-settings).

B reads each octet as decimal, strips leading zeros and saves duplicate addresses only once. When B creates the VPN, it calls `VpnService.Builder.addDnsServer()` for each saved address. The default is `8.8.8.8` alone. If you choose other servers, WGNI registers only those addresses. Android chooses which server to query and in what order. Invalid saved addresses disable **Connect** on B or trigger `DNS_CONFIG` at startup. Save a valid selection and reconnect.

**Private (RFC 1918) and CGNAT (`100.64.0.0/10`) DNS servers** require version 0.4.1 or later on both devices. A’s network must have a route to the server. Packets to these ranges are forwarded on every port, so a paired B can reach any internal host that A’s relay can reach.

WGNI excludes `0.0.0.0/8`, loopback (`127.0.0.0/8`), link-local (`169.254.0.0/16`) and addresses whose first octet is 224 or higher. It also excludes B’s TUN address `10.0.0.2` and `10.0.2.2`, which gnirehtet maps to A’s loopback. Version 0.4.1 also accepts documentation and test address ranges excluded in 0.4.0. Saving an address does not verify server reachability.

Standard DNS queries follow the same path as other IPv4 packets. A’s relay forwards them to the selected server on UDP or TCP port 53. Wi-Fi Aware encrypts the link between A and B. Choosing an address alone does not encrypt DNS traffic beyond A. Android Private DNS and apps using DNS over HTTPS (DoH) may handle queries differently.

If B sends a standard UDP port 53 query to a configured server and observes no DNS response from the configured servers for eight seconds, it displays **Connected · DNS response delayed**. A reply from either server clears the notice, even if an individual lookup failed. WGNI keeps the connection open without switching resolvers, sending test queries or collecting domain names. This notice does not assess TCP or encrypted DNS.

### 3. One round trip to a website

The diagram above follows a browser on B making an HTTPS connection over TCP port 443.

1. **B captures packets.** WGNI sets the TUN address to `10.0.0.2/32`, the IPv4 default route to `0.0.0.0/0` and the MTU to 1,500 bytes. Android routes IPv4 packets from apps using the VPN into TUN.
2. **B sends packets to A.** B writes allowed IPv4 packets back to back on one TCP stream. TCP does not preserve packet boundaries, so A reads the Total Length field of each IPv4 header to separate packets. A checks the packets again before forwarding them to the local relay.
3. **A contacts the server.** The relay identifies each flow by protocol, source and destination addresses, and both ports. For a new TCP flow it opens a socket from A to the web server. It reuses that socket for subsequent data in the flow. UDP flows use UDP sockets. Wi-Fi Aware encrypts the link between devices. With HTTPS, TLS protects the data all the way from the browser to the web server.
4. **B receives the response.** The relay builds IPv4 packets for B’s original flow. A sends them back to B, which writes them to TUN. Android delivers the response to the browser.

**IPv6 and IPv4.** The TCP connection between the devices uses IPv6. The app traffic it carries is IPv4 TCP or UDP. WGNI filters out packets with IPv4 options, fragments, ICMP, and loopback traffic. This is why `ping` is unsuitable as a connectivity test.

### Idle link checks

Since 0.4.2, WGNI enables TCP keepalive (`SO_KEEPALIVE`) on the socket between devices. With 0.4.2 or later on both devices, either side sends a `PING` after **20 seconds without receiving anything**. The peer replies with a `PONG`. Ordinary packets and heartbeat signals from the peer both count as signs of life. After three consecutive 10-second waits without a response, WGNI reports a `HEARTBEAT` failure. If Android reports a lost data path first, WGNI acts immediately.

Normally, this detects an unresponsive peer about 50 seconds after the last incoming packet. If power saving delays a check, WGNI does not count the delay as multiple failures. If Android ends only discovery, WGNI keeps using the established data path and socket while they remain healthy.

WGNI inserts heartbeat and stop signals only between IPv4 packets on the encrypted TCP stream between A and B. The receiving app consumes these signals locally. They never reach B’s VPN, the Termux relay, DNS resolvers or internet servers. With an older peer, WGNI skips these signals and B’s automatic recovery.

### Standby and reconnection

**One-time mode** allows each device two minutes for setup. A generates a fresh code when you start the next session. **Fixed mode** keeps A available for one receiver at a time. The table below covers fixed mode on two devices running 0.4.4.

| Action or event | What the app does |
| --- | --- |
| On both devices, choose **Fixed code → Set code → Save** | On A, tap **Generate** or enter 16 characters. Save the same code on B. Neither device needs to discover the other yet. |
| Start the relay and tap **Allow connections** on A | The foreground service responds to Wi-Fi Aware discovery requests and monitors cellular internet. By default, A waits indefinitely. A sharing timer limits the entire session. |
| Tap **Connect** on B | B begins discovery. A starts its own setup timer once it selects a peer and requests the data path. |
| Tap **Disconnect** on B or revoke VPN permission | B cancels retries and closes the VPN. A returns to standby with the same code. Tap **Connect** on B to start a new session. |
| Move out of range or temporarily lose Wi-Fi Aware after connecting | A returns to standby. B shows **Reconnecting** and tries to resume the same session once the link is available again. |
| A loses its default cellular network | A displays **Waiting for mobile data** and pauses forwarding until Android validates the default cellular network again. |
| The Termux relay stops on A | For a regular relay, A keeps access enabled while you restart the relay. Losing the timed relay ends sharing. |
| Tap **Stop allowing** on A | A stops listening, cancels retries and sends a stop signal to the connected B. B disconnects if it receives the signal. The code stays saved. |

**Setup timeouts.** In fixed mode, B has two minutes for the initial connection. If it receives no reply within five seconds of sending its discovery request, it restarts discovery within the original deadline. A has up to two minutes to complete setup after selecting a peer. The Wi-Fi Aware data path request itself has a 30-second timeout in both modes. The two-minute limit ends once connected.

**Automatic recovery.** B retries automatically only after a successful fixed code connection. With repeated failures, the delay before each retry increases from 1 to 2, 4, 8, 15 and finally 30 seconds. Each recovery attempt allows up to two additional minutes for discovery and setup. A sleeping device or Android power saving may delay recovery. Restart sharing manually after process termination or a reboot.

**VPN during recovery.** B keeps TUN and the DNS settings active and drops packets it cannot forward. Traffic resumes through the same TUN once a new path is ready. Apps may have to restart interrupted TCP or UDP sessions. Tap **Disconnect** to use B’s own internet connection.

**Session lifetime.** Each time you tap **Allow connections**, A generates a fresh random session ID. If B lost contact before receiving the stop signal, it may keep retrying. It stops recovery when it sees a different ID on the next connection attempt. If A remains unreachable, stop B manually.

**To rotate the code**, tap **Stop allowing** on A, then **Change**. Set a new code, tap **Save** and update only trusted receivers. **Delete** affects only the selected role on that device. Deleting B’s copy leaves A’s code unchanged.

If something goes wrong, check both screens. For example, if B’s VPN stops, A may report `DATA_LOST` or return to standby. If you launched the regular relay without `--timer`, press **Ctrl+C** in Termux on A to stop the relay when you finish sharing.

### Sharing timer

On A, the [app-controlled relay](../README.md#sharing-timer) uses the 0.4.4 script with `--timer`. It listens on `127.0.0.1:31418` for up to five minutes or five attempts. Termux stores a random salt and a PBKDF2-HMAC-SHA256 key in a private file under `~/.config/wgni/`. WGNI saves the 8-digit Relay PIN with Android Keystore encryption, separately from the fixed code. Treat both the PIN and the Termux file as secrets.

The app and script exchange fresh random values and check each other’s HMAC proofs. The first deadline is part of the app’s proof. Neither the PIN nor the fixed code crosses this socket. The script closes its listener after authentication, starts its own relay and verifies the 4-byte client ID on port `31416`. A waits for confirmation before allowing B to connect.

Each countdown uses Android’s `SystemClock.elapsedRealtime()` and an exact wakeup alarm. It starts when A allows connections or applies a new duration. Sleep, standby and retries count. Changing the wall clock leaves the deadline unchanged.

The control connection stays open even when the timer is off. A sends an updated deadline in milliseconds as an 8-byte big-endian integer. Zero disables the timer. Termux updates its Linux timer and confirms the value before Android replaces or cancels its alarm. The previous deadline remains in effect until confirmation. If confirmation fails or takes longer than five seconds, A ends sharing. A confirmed change keeps the same relay process, Wi-Fi Aware link and VPN.

At expiry or on **Stop allowing**, A cancels retries, sends a stop signal to a connected peer that supports it and closes the control connection. The script then stops its relay and exits. If the app process dies, the closed connection also triggers cleanup. As a backup, the script uses Linux `CLOCK_BOOTTIME` with one second of grace for the stop signal. Neither side needs to keep the CPU awake throughout the session.

## 简体中文

上图展示两台设备都使用 **0.4.4** 时的通信流程。两种模式下，WGNI 都会[检查空闲链路](#空闲链路检查)。使用固定代码时，连接意外中断后，WGNI 会尝试[自动恢复连接](#待机与重新连接)。[共享计时器](#共享计时器)会在 A 上建立一条本地控制连接。B 原有的 [DNS 设置](#dns-服务器选择与响应检查)仍然生效。

**固定代码模式** 自 0.3.0 起可用。保存代码和允许连接是两个独立的操作。两台设备保存同一代码后，B 每次连接时，A 都可以沿用该代码。B 连接前，需先在 A 上点按 **允许连接**。[设置固定代码](../README.md#固定代码) · [待机与重新连接](#待机与重新连接)

### 1. 两台设备如何找到彼此

在 A 上，使用一次性代码时点按 **开始共享**，使用固定代码时点按 **允许连接**。WGNI 会检查默认网络是否为已通过 Android 互联网连接验证的移动网络，并确认默认连接未使用 VPN。在 B 上点按 **连接** 后，如果尚未授权，Android 会请求 VPN 权限。B 收到中继的响应后才会创建 VPN 接口。

使用一次性代码时，A 每次开始共享都会生成一个随机代码。使用固定代码时，两台设备分别读取本地保存的代码。两种模式都用这个 16 位代码完成以下两项工作。

- **发现服务。** 两台设备分别在代码前加上对应模式的前缀，再计算 SHA-256 哈希值。一次性代码使用 `wgni-v2/`，固定代码使用 `wgni-fixed-v1/`。即使代码相同，不同模式生成的服务名也不同。设备将哈希值的前 12 个字节转换为 24 个十六进制字符，再在前面加上 `wgni-`，得到服务名。B 主动搜索该服务，A 响应对应的发现请求。代码输错时，通常会在发现阶段超时。
- **加密链路。** 两台设备都会去掉代码中的空格，将字母转成大写，再将代码用作 Wi-Fi Aware 的共享密码。发现消息中不包含明文代码。任何知道代码的设备都可以尝试连接，因此请只把代码告诉需要连接的对方。

WGNI 使用 Android Keystore 管理的密钥，通过 AES-GCM 分别加密提供端和接收端的固定代码。两个角色的代码保存在不同的文件中，这些文件不参与备份。应用不会将一次性代码写入磁盘。反复使用同一固定代码会产生相同的服务名，建议随机生成代码。应用根据代码允许连接，不另行核验设备身份。如果代码泄露，请在 A 上停止允许连接并修改代码。

A 在服务发现信息中公布支持的协议版本。两台设备都使用 0.4.2 或更高版本时，B 发送 `01 01`。A 向 Android 请求建立响应端的数据通道，然后回复 `02 01`。B 收到回复后才请求建立自己一侧的通道。如果一台设备使用旧版本，两台设备就沿用单字节请求 `01` 和应答 `02`。这些值均为十六进制。

**为什么无需在 Wi-Fi 列表中选择网络？** 两台设备通过 Wi-Fi Aware 直接通信。WGNI 不创建接入点，也不广播 SSID。即使发现失败，应用也不会切换到热点模式。其他设备仍可能检测到 Wi-Fi Aware 发现信号。

### 2. 从无线链路连接到中继

Android 提供链路本地 IPv6 地址，并指定数据通道使用的网络接口。这些地址仅用于两台设备之间的通信。频段由 Android 选择。在 Android 13 及更高版本上，如果系统提供信道信息，WGNI 会显示实际频率。

1. A 上的 WGNI 在 Wi-Fi Aware 地址的 TCP 端口 `31417` 上接受一个连接，并核对连接来源地址与 Android 提供的对端地址是否一致。
2. B 调用 `Network.bindSocket()` 将套接字绑定到 Wi-Fi Aware，再调用 `VpnService.protect()` 让隧道套接字绕过 VPN，随后连接 A。**从 0.2.1 开始，应用先初始化套接字，再请求保护**，修复了 0.2.0 中输入代码后可能立即断开的问题。
3. 两台设备都使用 0.4.2 或更高版本时，A 通过加密链路发送协议标识和 **8 字节的会话 ID**。在固定代码模式下自动恢复连接时，B 只接受与上次连接相同的会话 ID。A 等到 B 确认接受后才会继续。与旧版本设备连接时跳过此步骤。
4. A 连接到本机 Termux 中运行的 gnirehtet 中继，地址为 `127.0.0.1:31416`。中继发回 **4 字节的客户端 ID**，由 A 转发给 B。该 ID 由中继分配，与配对代码和会话 ID 无关。
5. B 读完全部 4 个字节后，打开 Android 的虚拟网络接口 **TUN**。恢复连接时会沿用现有的 TUN。WGNI 从该接口读取发出的 IP 数据包，并将返回的数据包写入该接口。

A 发出客户端 ID 后显示 **已连接**，B 在 TUN 就绪后也会显示此状态。此时两台设备都还没有测试能否访问外部服务器。要验证互联网连接，请关闭 B 的移动数据并断开其他互联网连接，然后在 B 上打开一个未缓存的 HTTPS 网页。更多检查步骤见[真机测试清单](aware-test.md#简体中文)。

### DNS 服务器选择与响应检查

连接前，在 B 上打开 **DNS 设置**，选择预设服务器或在 **自定义** 下输入一到两个 IPv4 地址，然后点按 **保存**。连接期间只能查看设置。详见[可选服务器和输入规则](../README.md#dns-设置)。

B 将 IPv4 地址的每一段按十进制解析，去掉前导零和重复地址。创建 VPN 时，B 会为每个已保存的地址调用 `VpnService.Builder.addDnsServer()`。默认只使用 `8.8.8.8`。选择其他服务器后，WGNI 只注册所选地址，由 Android 决定查询哪个服务器以及查询顺序。保存的地址无效时，B 上的 **连接** 按钮会停用，或在连接开始时显示 `DNS_CONFIG`。请重新保存有效的 DNS 设置后再连接。

如果 DNS 服务器使用 **私有地址（RFC 1918）或 CGNAT 地址（`100.64.0.0/10`）**，两台设备都需要安装 0.4.1 或更高版本，并且 A 所在的网络必须能访问该服务器。对于这些网段，WGNI 会转发所有端口的数据包，因此配对后的 B 可以访问 A 的中继能够访问的内网主机。

WGNI 排除 `0.0.0.0/8`、环回地址（`127.0.0.0/8`）、链路本地地址（`169.254.0.0/16`）和第一段为 224 或更大的地址。此外，WGNI 还排除 B 的 TUN 地址 `10.0.0.2` 和 gnirehtet 会映射到 A 环回地址的 `10.0.2.2`。从 0.4.1 开始，也可以输入 0.4.0 曾排除的文档和测试用地址。保存地址时，应用不会检查服务器是否可达。

普通 DNS 查询与其他 IPv4 数据包沿相同路径到达 A 的中继，再由中继转发到所选服务器的 UDP 或 TCP 端口 53。Wi-Fi Aware 负责加密 A 与 B 之间的链路。仅指定服务器地址不会加密 A 与 DNS 服务器之间的通信。Android 的私人 DNS 或应用内的 DNS over HTTPS（DoH）可能会改变查询路径。

B 向已配置服务器的 UDP 端口 53 发送普通 DNS 查询后，如果八秒内没有收到任何已配置服务器的响应，就会显示 **已连接 · DNS 响应延迟**。任一服务器返回响应后，提示就会消失，即使某个域名解析失败也是如此。WGNI 会保持连接和原有的 DNS 设置，不会另发测试查询或收集域名。此提示无法判断 TCP 或加密 DNS 的状态。

### 3. 一次网页请求的往返过程

上图以 B 的浏览器通过 TCP 端口 443 建立 HTTPS 连接为例。

1. **B 读取数据包。** WGNI 将 TUN 地址设为 `10.0.0.2/32`，IPv4 默认路由设为 `0.0.0.0/0`，MTU 设为 1,500 字节。Android 将使用此 VPN 的应用发出的 IPv4 数据包送入 TUN。
2. **B 将数据包发送给 A。** B 将通过检查的 IPv4 数据包依次写入同一条 TCP 字节流。由于 TCP 不保留数据包边界，A 读取每个 IPv4 首部中的总长度字段来区分数据包。A 再次检查这些数据包，然后转发给本机中继。
3. **A 连接网站服务器。** 中继根据协议、源地址、目的地址以及两端的端口区分数据流。对于新的 TCP 数据流，中继从 A 向网站服务器打开套接字，后续数据沿用该套接字。UDP 数据流使用 UDP 套接字。Wi-Fi Aware 对设备之间的链路加密。使用 HTTPS 时，TLS 会保护浏览器与网站服务器之间传输的数据。
4. **B 接收响应。** 中继根据 B 的原始数据流重新构造 IPv4 数据包。A 将这些数据包发回 B，B 把它们写入 TUN，Android 再将响应交给浏览器。

**IPv6 和 IPv4 的用途。** 两台设备之间的 TCP 连接使用 IPv6，连接中承载的应用流量是 IPv4 上的 TCP 或 UDP。WGNI 会过滤带有 IPv4 选项的数据包、分片数据包、ICMP 数据包以及环回流量，因此不适合用 `ping` 测试连接。

### 空闲链路检查

从 0.4.2 开始，WGNI 在两台设备之间的 TCP 套接字上启用保活功能（`SO_KEEPALIVE`）。如果双方都使用 0.4.2 或更高版本，任一方 **连续 20 秒没有收到对方的任何数据** 时，就会发送 `PING`，对方会回复 `PONG`。收到普通数据包或心跳信号都表明对方仍然在线。如果连续三次等待十秒都未收到响应，WGNI 会报告 `HEARTBEAT` 错误。如果 Android 先报告数据通道已断开，WGNI 会立即处理。

正常情况下，从最后一次收到数据起约 50 秒后，WGNI 就能判断对端已无响应。如果省电模式导致检查延迟，WGNI 不会将这段延迟算作多次失败。如果 Android 只结束了服务发现会话，而已建立的数据通道和套接字仍然正常，WGNI 会继续传输。

A 与 B 通过加密的 TCP 字节流传输数据。WGNI 只在这条字节流的 IPv4 数据包之间插入心跳和停止信号。接收端应用在本机处理这些信号，不会将其转发到 B 的 VPN、Termux 中继、DNS 服务器或互联网服务器。与旧版本设备连接时，双方不使用这些信号，B 也不会自动恢复连接。

### 待机与重新连接

使用 **一次性代码** 时，两台设备各有两分钟建立连接。下次开始共享时，A 会生成新代码。使用 **固定代码** 时，A 可以持续等待连接，每次允许一台接收端设备连接。下表说明双方都使用 0.4.4 和固定代码时的行为。

| 操作或事件 | 应用行为 |
| --- | --- |
| 两台设备都选择 **固定代码 → 设置代码 → 保存** | 在 A 上点按 **随机生成** 或手动输入 16 位代码，在 B 上保存相同代码。此时两台设备无需相互发现。 |
| 在 A 上启动中继并点按 **允许连接** | 前台服务响应 Wi-Fi Aware 发现请求并监测移动网络连接。默认可无限期等待。共享计时器会限制整个会话的时长。 |
| 在 B 上点按 **连接** | B 开始搜索。A 选定对端并请求建立数据通道后，才开始计算 A 的连接超时时间。 |
| 在 B 上点按 **断开连接** 或撤销 VPN 权限 | B 取消重试并关闭 VPN。A 沿用原代码再次待机。在 B 上点按 **连接** 即可发起新会话。 |
| 连接后离开无线覆盖范围，或 Wi-Fi Aware 暂时不可用 | A 会恢复待机，B 显示 **正在恢复连接**。链路恢复后，B 会尝试重新接入同一会话。 |
| A 失去默认移动网络连接 | A 显示 **正在等待移动数据** 并暂停转发，直到 Android 再次验证默认移动网络可以访问互联网。 |
| A 上的 Termux 中继停止 | 使用普通中继时，A 会继续允许连接，等待你重启中继。定时中继停止时，A 会结束共享。 |
| 在 A 上点按 **停止允许连接** | A 停止监听，取消重试并向已连接的 B 发送停止信号。B 收到信号后断开连接。已保存的代码会保留。 |

**连接超时。** 使用固定代码时，B 首次连接最多等待两分钟。如果发送发现请求后五秒内未收到回复，B 会在剩余时间内重新搜索。A 选定对端后，最多有两分钟完成连接。两种模式下，请求建立 Wi-Fi Aware 数据通道的超时时间均为 30 秒。连接建立后，两分钟的限制随即解除。

**自动恢复。** 只有使用固定代码成功建立过连接，B 才会自动重试。如果连续失败，两次重试的间隔依次为 1、2、4、8、15 秒，之后保持在 30 秒。每次恢复尝试另有最多两分钟用于发现和建立连接。设备休眠或 Android 省电策略可能延长恢复时间。进程结束或设备重启后，需要手动重新启动共享。

**恢复期间的 VPN。** B 保持原来的 TUN 和 DNS 设置，丢弃无法转发的数据包。新通道就绪后，B 通过同一 TUN 恢复传输。应用可能需要重新建立中断的 TCP 或 UDP 会话。如需使用 B 自己的互联网连接，请点按 **断开连接**。

**会话有效期。** 每次点按 **允许连接** 时，A 都会生成新的随机会话 ID。如果 B 在收到停止信号之前已与 A 失去联系，就可能继续重试。再次连接时，如果发现会话 ID 已改变，B 会停止恢复。如果始终找不到 A，请在 B 上手动断开连接。

**更换代码时**，先在 A 上点按 **停止允许连接**，再点按 **修改**。设置新代码并点按 **保存**，然后只在可信的接收端上更新代码。**删除** 仅影响当前设备上所选角色的代码。删除 B 上的代码不会改变 A 上的代码。

出现问题时，请对照两台设备上的诊断信息。例如，B 的 VPN 停止时，A 可能显示 `DATA_LOST` 或恢复待机。使用不带 `--timer` 的普通中继时，结束共享后请在 A 的 Termux 中按 **Ctrl+C** 停止中继。

### 共享计时器

在 A 上使用[应用控制的中继](../README.md#共享计时器)时，请使用带 `--timer` 参数的 0.4.4 版脚本。脚本在 `127.0.0.1:31418` 上最多等待 5 分钟，最多尝试 5 次。Termux 在 `~/.config/wgni/` 下的私有文件中保存随机盐值和 PBKDF2-HMAC-SHA256 派生密钥。WGNI 使用 Android Keystore 保护的密钥加密保存 8 位中继 PIN 码，与固定代码分开存储。请妥善保管 PIN 码和 Termux 中的密钥文件。

应用与脚本交换本次连接的随机数，并相互验证 HMAC。应用的验证数据中包含首次截止时间。PIN 码和固定代码均不会通过该连接传输。验证成功后，脚本停止监听，启动自己的中继进程，并在端口 `31416` 上检查 4 字节客户端 ID。A 收到确认后才允许 B 连接。

每次倒计时从 A 允许连接或应用新时长时开始。Android 使用 `SystemClock.elapsedRealtime()` 计算截止时间，并设置精确唤醒闹钟。休眠、待机和重试均计入时长。调整系统日期和时间不会改变截止时间。

即使关闭计时器，控制连接也会保持。A 使用 8 字节大端整数发送新的截止时间，单位为毫秒，零表示关闭计时器。Termux 更新 Linux 计时器并确认新值后，Android 才会替换或取消闹钟。确认之前原截止时间仍然有效。若确认失败或超过 5 秒仍未收到确认，A 将结束共享。成功调整计时器时，原中继进程、Wi-Fi Aware 链路和 VPN 均保持运行。

计时结束或点按 **停止允许连接** 时，A 会取消重试，向支持停止信号的已连接设备发送该信号，并关闭控制连接。脚本随即停止自己的中继进程并退出。应用进程意外退出时，连接关闭也会触发清理。脚本还使用 Linux 的 `CLOCK_BOOTTIME` 独立计时，额外留出 1 秒用于发送停止信号。应用和脚本都无需让 CPU 在整个会话期间保持唤醒。

## Source

Open the file links in the [source repository](https://github.com/gys0821/wireless_gnirehtet). The release ZIP omits the source tree.

请在[源码仓库](https://github.com/gys0821/wireless_gnirehtet)中打开下表的文件链接。发布的 ZIP 压缩包不含源码目录。

| Implementation / 实现 | Responsibility / 功能 |
| --- | --- |
| [MainActivity.kt](../android/aware/src/main/java/io/github/gys0821/wgni/MainActivity.kt) · [CodeDialogs.kt](../android/aware/src/main/java/io/github/gys0821/wgni/CodeDialogs.kt) | Role and mode selection, code setup and deletion / 角色与模式选择、代码设置与删除 |
| [DnsDialog.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsDialog.kt) · [DnsSettings.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsSettings.kt) | DNS selection, validation and storage / 选择 DNS 服务器、验证和保存地址 |
| [DnsMonitor.kt](../android/aware/src/main/java/io/github/gys0821/wgni/DnsMonitor.kt) | Delayed UDP DNS response notice / UDP DNS 响应延迟提示 |
| [FixedCodes.kt](../android/aware/src/main/java/io/github/gys0821/wgni/FixedCodes.kt) | Encrypted storage for each role / 按角色加密存储代码 |
| [PairCode.kt](../android/aware/src/main/java/io/github/gys0821/wgni/PairCode.kt) | Code generation and service name derivation / 生成代码并计算服务名 |
| [AwareLink.kt](../android/aware/src/main/java/io/github/gys0821/wgni/AwareLink.kt) | Discovery, rediscovery and encrypted data path / 发现服务、重新搜索和建立加密数据通道 |
| [LinkService.kt](../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt) | Standby, retries, VPN setup and cleanup / 待机、重试、设置和关闭 VPN |
| [TimerControls.kt](../android/aware/src/main/java/io/github/gys0821/wgni/TimerControls.kt) | Duration, Relay PIN and alarm access / 时长、中继 PIN 码和闹钟权限 |
| [ShareTimer.kt](../android/aware/src/main/java/io/github/gys0821/wgni/ShareTimer.kt) · [timed_relay.py](../termux/timed_relay.py) | Sharing deadline and relay shutdown / 共享截止时间与中继自动关闭 |
| [Transfer.kt](../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt) | Sockets, packet checks and bidirectional transfer / 套接字、数据包检查与双向传输 |
| [PeerWire.kt](../android/aware/src/main/java/io/github/gys0821/wgni/PeerWire.kt) | Idle link checks and stop signals / 空闲链路检查与停止信号 |
| [TunnelSession.kt](../android/aware/src/main/java/io/github/gys0821/wgni/TunnelSession.kt) | B’s VPN during recovery / 恢复连接时维持 B 的 VPN |
| [relay.sh](../termux/relay.sh) · [gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay) | Termux relay and outbound sockets / Termux 中继与对外连接 |

[Android Wi-Fi Aware](https://developer.android.com/develop/connectivity/wifi/wifi-aware) · [Android VpnService](https://developer.android.com/reference/android/net/VpnService) · [addDnsServer](https://developer.android.com/reference/android/net/VpnService.Builder#addDnsServer(java.net.InetAddress))
