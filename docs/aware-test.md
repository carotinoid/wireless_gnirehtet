# WGNI Aware 0.4.4 · Device test checklist / 真机测试清单

[English](#english) · [简体中文](#简体中文)

## English

**A** shares its mobile connection. **B** receives it. **C** is a third device that only scans for Wi-Fi networks. A successful connection between two devices was reported for 0.2.1. Repeat these checks on physical devices running 0.4.4. For sections 1–6, leave **Sharing timer** off and run the regular relay.

### 1. Check the Wi-Fi network list

On A and B, leave Wi-Fi on and turn off mobile hotspots and Wi-Fi Direct. Before starting WGNI, record the networks in C’s Wi-Fi settings. Refresh the list several times at each stage. Check whether any new network, including a hidden one, appears and disappears as WGNI starts and stops. You can run this test without installing 0.1.0.

| Stage | New network on C? | Status on A and B |
| --- | --- | --- |
| Before starting WGNI | | |
| A displays a one-time code | | |
| B enters the code and connects | | |
| B transfers data over the internet | | |
| Wrong code, failed connection or timeout | | |
| After stopping and restarting WGNI | | |

**Pass** if no WGNI access point appears at any stage. Wi-Fi Aware discovery frames may still be detectable by other equipment. On devices without Wi-Fi Aware support, verify that WGNI cannot start a connection.

### 2. Test internet access

**These tests use mobile data on A.** Record the model and Android version of both devices. Keep pairing codes and personal identifiers out of the test notes. Use **One-time code** for these checks. Section 6 covers recovery with a fixed code.

- [ ] On B, turn off mobile data and disconnect from Wi-Fi networks. Keep Wi-Fi enabled. Confirm that a fresh HTTPS request fails before connecting.
- [ ] Enter a different code on B and verify that the connection fails. Start again with a new code.
- [ ] Connect using the correct code. On B, verify DNS resolution and open a new HTTPS page. Download an uncached file and check its size and hash.
- [ ] Turn off mobile data on A and verify that internet transfers stop. Restore mobile data, reconnect with a new code and repeat the test.
- [ ] Stop the relay on A and verify that internet transfers stop. Restart the relay, reconnect with a new code and repeat the test.

### 3. Diagnose a disconnect after code entry

1. Install the 0.4.4 APK on both devices and select **One-time code**. Run just one relay in Termux on A. Tap **Start sharing** on A, enter the new code on B and tap **Connect**. Approve the VPN if prompted.
2. When B shows the VPN icon, open a new HTTPS page with all other internet connections on B disabled.
3. If the test fails, press and hold the diagnostic text on each device to copy it before retrying. Record both models, Android versions and whether the VPN icon appeared on B. **Never record the 16-character code.**

| Diagnostic | What to check |
| --- | --- |
| `AWARE_SESSION`, `DISCOVERY_ENDED` | Android ended the Wi-Fi Aware session or discovery. |
| `DATA_UNAVAILABLE`, `DATA_LOST` | The data path failed to open or closed. Check both screens because a failure on one device can disconnect the other. |
| `A · LISTEN`, `A · ACCEPT`, `A · PEER_CHECK` | A opens a listening port on Wi-Fi Aware, accepts B’s connection and verifies B’s address. |
| `B · NETWORK_BIND`, `B · VPN_PROTECT`, `B · TCP_CONNECT` | B binds the socket to Wi-Fi Aware, excludes it from the VPN and connects to A. |
| `A · RELAY_CONNECT`, `A · RELAY_ID` | A connects to the local relay and reads its 4-byte client ID. |
| `A · SEND_ID`, `B · RECEIVE_ID` | A sends B the session information or relay ID. Check both screens for handshake errors. |
| `HEARTBEAT` | The peer missed three consecutive heartbeat checks. Check the distance, screen and power-saving settings, and diagnostics on both devices. |
| `B · REMOTE_STOP`, `B · WINDOW_CHANGED` | B received a stop signal or detected that A ended the previous session during recovery. Tap **Allow connections** on A if needed, then **Connect** on B. |
| `B · DNS_CONFIG` | B cannot use the saved DNS addresses. Open **DNS settings**, correct the addresses or select **Default**, then save. |
| `B · VPN_START` | Check VPN authorization on B and whether another VPN is running. |
| `B · VPN_ROUTE` | Android could not associate the existing VPN with the restored Wi-Fi Aware link. Check whether the next retry succeeds. |
| `PEER_READ`, `PEER_WRITE`, `RELAY_READ`, `RELAY_WRITE`, `VPN_READ`, `VPN_WRITE` | A packet read or write failed on the indicated connection or interface. |

Diagnostics show the device role, failed operation and, when available, exception type and system error. They omit the pairing code, addresses and exception message. If the Termux prompt has yet to return, the relay may still be running. Check A’s diagnostics to see whether it received the 4-byte response.

#### Why 0.2.0 could disconnect

Version 0.2.0 showed the same disconnect message for Wi-Fi Aware shutdowns, socket failures and VPN I/O errors. B called `VpnService.protect()` on a new socket before Android’s [Socket implementation](https://github.com/LineageOS/android_libcore/blob/lineage-22.2/ojluni/src/main/java/java/net/Socket.java#L1898) had created a file descriptor. When [VpnService](https://github.com/LineageOS/android_frameworks_base/blob/lineage-22.2/core/java/android/net/VpnService.java#L269) passed the initial value of `-1` to [netd](https://github.com/LineageOS/android_system_netd/blob/lineage-22.2/client/NetdClient.cpp#L99), netd rejected it. B stopped before reaching A’s listening port.

Since 0.2.1, B first calls [Network.bindSocket()](https://github.com/LineageOS/android_packages_modules_Connectivity/blob/lineage-22.2/framework/src/android/net/Network.java#L400) to initialize the socket. If VPN protection then fails, B skips the TCP connection attempt.

### 4. Test fixed codes

Follow the [fixed code setup instructions](../README.md#fixed-code) for the mode introduced in 0.3.0. Keep the code private throughout the test.

- [ ] On A, tap **Generate** and **Save**. Save the same code on B. Reopen both apps and verify that the code stays hidden.
- [ ] Start the relay on A and tap **Allow connections**. Leave A’s screen off for five minutes. On B, disable other internet connections, tap **Connect** and open a new HTTPS page.
- [ ] On B, tap **Disconnect** and immediately reconnect. Repeat three times without touching A.
- [ ] In A’s notification, tap **Stop allowing**. Verify that the connection ends and B cannot reconnect until A allows connections again.
- [ ] On A, change the fixed code and allow connections again. Confirm that B cannot connect with the old code or in one-time mode. Save the new fixed code on B and connect.
- [ ] Tap **Stop allowing** on A and delete the fixed code. Select **One-time code** on both devices and repeat the network list and internet access checks in sections 1 and 2.

### 5. Test DNS settings and response delays

If you deleted the fixed code in section 4, save a matching code on both devices again. Before testing [DNS settings](../README.md#dns-settings), record the Android Private DNS and browser Secure DNS (DoH) settings on B. Temporarily turn both off for plain DNS tests and restore them afterward. Use uncached domain names and an app that uses the Android system resolver.

- [ ] Verify that **DNS settings** is hidden on A and that B initially lists only `8.8.8.8`. Open a new HTTPS page in both one-time and fixed modes.
- [ ] Disconnect B, select **Cloudflare** and save. Reopen the app and reconnect with the existing fixed code. Verify that the saved DNS choice persists and that editing is disabled while connected.
- [ ] Choose **Custom**. Test one IPv4 address, then two. Enter `001.001.001.001` for **DNS 1** and `1.1.1.1` for **DNS 2**. Verify that only one copy of `1.1.1.1` is saved.
- [ ] Check that the app rejects a blank **DNS 1**, octets above 255, `10.0.0.2`, `10.0.2.2`, loopback and link-local addresses, IPv6, hostnames and addresses with a port.
- [ ] With both devices on 0.4.4, test private and carrier-grade NAT (CGNAT) DNS addresses separately on B. Use test servers reachable from A’s relay. Verify that the servers receive queries from B without another prompt on A. If A’s relay can reach an internal test server through a VPN while WGNI still uses mobile data as its default network, also check HTTPS access from B.
- [ ] If you manage a test DNS server, save only its address. Connect and confirm that it receives a query. Pause replies on UDP port 53 and send another query from B. After about eight seconds, B should show **Connected · DNS response delayed** and stay connected. Restore replies and verify that the warning clears when B receives a response to a new query.
- [ ] Restore **Default** on B and reconnect. If the app reports a DNS configuration error, save a valid address and try again. A successful HTTPS request alone cannot identify which resolver handled the query.

### 6. Test idle connections and automatic recovery

Install 0.4.4 on both devices and connect with a fixed code. Open a fresh HTTPS page on B before and after each test. For any failure, record the time, messages on both devices, screen and power-saving states, and any displayed frequency and retry count. Record whether the connection stayed up or recovered after a break.

- [ ] Leave the devices side by side for 10 minutes without downloads or streaming. Check that **Last reply** updates regularly. Then leave both screens off for at least 30 minutes. Wake the devices and check internet access without reconnecting manually. Check **Automatic recoveries** on B. The count appears after the first successful recovery.
- [ ] Take B out of range. Verify that B shows **Reconnecting** and the VPN icon. After more than two minutes, return to range and verify that B reconnects automatically with the same DNS settings. On B, turn Wi-Fi off briefly and back on to test recovery again.
- [ ] Turn off only mobile data on A. While A shows **Waiting for mobile data**, verify that traffic does not switch to another route. Turn mobile data back on and confirm that the connection recovers after Android validates LTE or 5G.
- [ ] Press **Ctrl+C** in Termux on A. Leave **Allow connections** enabled. Run the installed `relay.sh` once and check that the connection recovers.
- [ ] During recovery, tap **Disconnect** on B. The VPN icon should disappear and B should stay disconnected when back in range. Reconnect and repeat by revoking WGNI’s VPN permission in B’s Android settings.
- [ ] While connected, tap **Stop allowing** on A and check that B disconnects when it receives the signal. Reconnect, move B out of range and stop allowing connections on A. Allow connections again with the same code. When B returns, it should detect the new session and stop recovery. Tap **Connect** on B to join the new session.
- [ ] Attempt the first connection on B before A allows connections. Verify that B times out after two minutes with no VPN left running. Separately, connect with a one-time code, move B out of range and return. B should stay disconnected.
- [ ] If a device running 0.4.1 is available, pair it with a device running 0.4.4 and test both role assignments. HTTPS should work. Automatic recovery should stay disabled.

### 7. Test timed sharing

On A, stop the regular relay and follow the [sharing timer instructions](../README.md#sharing-timer). Keep both the PIN and the fixed code out of test notes.

- [ ] Verify that only **A · Provider → Fixed code** offers the timer. With the timer enabled, a blank or invalid duration, a wrong PIN or a missing relay must prevent sharing.
- [ ] Choose an 8-digit PIN starting with zero. Reopen the app and restart the script. Check that the saved PIN works with the input blank. Use `--set-pin` to change it. Verify that the previous PIN fails and the new one works. Forget the PIN in the app and confirm that the fixed code remains.
- [ ] Start `--timer` with **Sharing timer** unchecked. Connect B, then start a one-minute timer. Extend it to three minutes and verify that B can still open a new page after the first deadline. Shorten it to one minute and check the new countdown.
- [ ] Before expiry, tap **Turn off timer**. Check that the countdown disappears from the app and notification. Wait past the last deadline. Verify that B is still connected and the same relay is running. Restart the timer and verify automatic shutdown.
- [ ] On Android 12 or later, deny **Alarms & reminders** access and verify that timed sharing stays off. Grant access, return and tap **Allow connections** again.
- [ ] Set one minute, lock A and leave B disconnected. After expiry, verify that A has stopped waiting, the notification is gone, Termux shows the prompt and B cannot connect.
- [ ] Set three minutes. Connect B, disconnect it, then reconnect it. Check that A’s countdown keeps running. Lock A and confirm that sharing still ends at the original deadline. Check that B receives the stop signal and closes its VPN.
- [ ] Repeat with mobile data off on A during expiry. Restore data and check that A stays idle. If B missed the stop signal, tap **Disconnect** on B.
- [ ] Tap **Stop allowing** in A’s notification before expiry. Verify that the timed relay exits and an unrelated Termux session stays open. Start a new timed session and check that the previous deadline cannot stop it.
- [ ] Press **Ctrl+C** in the timed Termux session. Verify that A stops allowing connections. Start another timed session, force-stop WGNI on A and verify that the relay exits.

## 简体中文

**A** 共享移动网络，**B** 接收共享的网络，**C** 是仅用于扫描 Wi-Fi 网络的第三台设备。已有用户报告两台设备在 0.2.1 版上成功连接。请在安装了 0.4.4 版的真机上重新测试以下项目。测试第 1 至 6 节时，请关闭 **共享计时器** 并使用普通中继。

### 1. 检查 Wi-Fi 网络列表

在 A 和 B 上保持 Wi-Fi 开启，关闭移动热点和 Wi-Fi 直连。启动 WGNI 前，先记录 C 的 Wi-Fi 设置中列出的网络。在各个阶段多次刷新列表，观察是否有新网络（包括隐藏网络）随 WGNI 的启停而出现或消失。无需安装 0.1.0 版进行对照。

| 测试阶段 | C 上是否出现新网络 | A 和 B 的状态 |
| --- | --- | --- |
| 启动 WGNI 前 | | |
| A 显示一次性代码时 | | |
| B 输入代码并连接时 | | |
| B 通过互联网传输数据时 | | |
| 代码错误、连接失败或超时时 | | |
| 停止并重启 WGNI 后 | | |

**通过条件**为各阶段的列表中均未出现 WGNI 接入点。其他设备仍有可能检测到 Wi-Fi Aware 发现帧。如果设备不支持 Wi-Fi Aware，请确认 WGNI 无法发起连接。

### 2. 测试互联网连接

**测试会消耗 A 的移动数据流量。** 记录两台设备的型号和 Android 版本。请勿记录配对代码或个人身份信息。本节使用**一次性代码**，固定代码模式的自动恢复测试见第 6 节。

- [ ] 在 B 上关闭移动数据，断开已连接的 Wi-Fi 网络，保持 Wi-Fi 功能开启。确认连接 WGNI 前发起的新 HTTPS 请求失败。
- [ ] 在 B 上输入不同的代码，确认无法建立连接。生成新代码后重试。
- [ ] 使用正确的代码连接。在 B 上确认 DNS 解析成功，打开新的 HTTPS 网页，下载未缓存的文件并核对文件大小和哈希值。
- [ ] 关闭 A 的移动数据，确认互联网数据传输停止。恢复移动数据后，使用新代码重新连接并重复测试。
- [ ] 停止 A 上的中继，确认互联网数据传输停止。重启中继后，使用新代码重新连接并重复测试。

### 3. 排查输入代码后断开连接的问题

1. 在两台设备上安装 0.4.4 版 APK，选择**一次性代码**。在 A 的 Termux 中只运行一个中继进程。点按 A 上的**开始共享**，在 B 上输入新代码并点按**连接**。如果系统提示，请批准 VPN 连接。
2. 当 B 显示 VPN 图标时，确保 B 没有其他互联网连接，然后打开新的 HTTPS 网页。
3. 如果测试失败，请在重试前长按两台设备上的诊断信息并复制。记录设备型号、Android 版本和 B 是否显示 VPN 图标。**请勿记录 16 位代码。**

| 诊断信息 | 检查内容 |
| --- | --- |
| `AWARE_SESSION`、`DISCOVERY_ENDED` | Android 终止了 Wi-Fi Aware 会话或设备发现。 |
| `DATA_UNAVAILABLE`、`DATA_LOST` | 数据通道建立失败或已断开。一端出错也可能使另一端断开，请对照两台设备的诊断信息。 |
| `A · LISTEN`、`A · ACCEPT`、`A · PEER_CHECK` | A 在 Wi-Fi Aware 上打开监听端口，接受 B 的连接并核对 B 的地址。 |
| `B · NETWORK_BIND`、`B · VPN_PROTECT`、`B · TCP_CONNECT` | B 将套接字绑定到 Wi-Fi Aware，将其排除在 VPN 之外，然后连接 A。 |
| `A · RELAY_CONNECT`、`A · RELAY_ID` | A 连接本地中继，读取 4 字节的客户端 ID。 |
| `A · SEND_ID`、`B · RECEIVE_ID` | A 将会话信息或中继分配的 ID 发给 B。请检查两台设备上是否有握手错误。 |
| `HEARTBEAT` | 对端连续三次未响应心跳检测。请检查设备间距、两台设备的屏幕和省电状态以及其他诊断信息。 |
| `B · REMOTE_STOP`、`B · WINDOW_CHANGED` | B 收到停止信号，或在恢复过程中发现 A 已结束上一次会话。必要时先在 A 上点按**允许连接**，再在 B 上点按**连接**。 |
| `B · DNS_CONFIG` | B 无法使用已保存的 DNS 地址。打开 **DNS 设置**，修改地址或选择**默认**，然后保存。 |
| `B · VPN_START` | 请检查 B 上的 VPN 权限以及是否有其他 VPN 正在运行。 |
| `B · VPN_ROUTE` | Android 无法将现有 VPN 关联到恢复后的 Wi-Fi Aware 网络。请检查下次重试能否恢复连接。 |
| `PEER_READ`、`PEER_WRITE`、`RELAY_READ`、`RELAY_WRITE`、`VPN_READ`、`VPN_WRITE` | 在相应的连接或接口上读写数据包时发生错误。 |

诊断信息包含设备角色、出错的操作以及可获取的异常类型和系统错误，不含配对代码、连接地址或异常消息正文。Termux 未返回命令提示符时，中继进程可能仍在运行。请查看 A 的诊断信息，确认是否收到中继返回的 4 字节响应。

#### 0.2.0 版可能断开连接的原因

在 0.2.0 版中，Wi-Fi Aware 会话结束、套接字故障和 VPN 读写错误都会显示同一条断开提示。B 在新套接字上调用 `VpnService.protect()` 时，Android 的 [Socket 实现](https://github.com/LineageOS/android_libcore/blob/lineage-22.2/ojluni/src/main/java/java/net/Socket.java#L1898) 尚未创建文件描述符。[VpnService](https://github.com/LineageOS/android_frameworks_base/blob/lineage-22.2/core/java/android/net/VpnService.java#L269) 将初始值 `-1` 传给 [netd](https://github.com/LineageOS/android_system_netd/blob/lineage-22.2/client/NetdClient.cpp#L99) 后，netd 会拒绝请求。此时 B 在连接 A 的监听端口前就已停止。

从 0.2.1 版起，B 先调用 [Network.bindSocket()](https://github.com/LineageOS/android_packages_modules_Connectivity/blob/lineage-22.2/framework/src/android/net/Network.java#L400) 初始化套接字，再请求 VPN 保护。如果保护失败，B 不会尝试建立 TCP 连接。

### 4. 测试固定代码

参照[固定代码设置说明](../README.md#固定代码)测试 0.3.0 版引入的固定代码模式。请勿在测试记录中写入实际代码。

- [ ] 在 A 上依次点按**随机生成**和**保存**，在 B 上保存相同的代码。重新打开两台设备上的应用，确认代码仍处于隐藏状态。
- [ ] 在 A 上启动中继并点按**允许连接**。将 A 的屏幕关闭 5 分钟。在 B 上断开其他互联网连接，点按**连接**并打开新的 HTTPS 网页。
- [ ] 在 B 上点按**断开连接**后立即重新连接。连续测试三次，期间不操作 A。
- [ ] 在 A 的通知中点按**停止允许连接**。确认当前连接已断开，且在 A 再次允许连接前，B 无法重新连接。
- [ ] 在 A 上修改固定代码并再次允许连接。确认 B 使用旧代码或选择一次性代码模式时均无法连接。在 B 上保存新的固定代码后连接。
- [ ] 在 A 上点按**停止允许连接**并删除固定代码。在两台设备上选择**一次性代码**，重复第 1 节和第 2 节的 Wi-Fi 网络列表及互联网连接测试。

### 5. 测试 DNS 设置和响应延迟

如果已在第 4 节删除了固定代码，请在两台设备上重新保存相同的代码。测试 [DNS 设置](../README.md#dns-设置)前，记录 B 的 Android 私人 DNS 和浏览器安全 DNS（DoH）设置。测试普通 DNS 时暂时关闭这两项功能，测试结束后恢复原设置。使用未缓存的域名以及通过 Android 系统进行 DNS 解析的应用。

- [ ] 选择 A 角色时应隐藏 **DNS 设置**。B 的初始设置应只有 `8.8.8.8`。分别使用一次性代码和固定代码连接，打开新的 HTTPS 网页。
- [ ] 在 B 上断开连接，选择 **Cloudflare** 并保存。重新打开应用，使用原有固定代码连接。确认 DNS 设置仍然生效，且连接期间无法修改。
- [ ] 选择**自定义**，分别测试一个和两个 IPv4 地址。在 **DNS 1** 中输入 `001.001.001.001`，在 **DNS 2** 中输入 `1.1.1.1`，确认只保存了一个 `1.1.1.1`。
- [ ] 确认 **DNS 1** 留空或 IPv4 地址中有任何一段大于 255 时无法保存。应用还应拒绝 `10.0.0.2`、`10.0.2.2`、环回地址、链路本地地址、IPv6 地址、主机名和带端口号的地址。
- [ ] 将两台设备都更新至 0.4.4 版，在 B 上分别测试私有地址和运营商级 NAT（CGNAT）共享地址的 DNS 服务器。选择 A 的中继可访问的测试服务器，确认服务器能收到 B 的查询，且 A 无需额外确认。如果 A 上的 WGNI 仍以移动数据为默认网络，而中继能通过 VPN 访问内部测试服务器，还应在 B 上测试 HTTPS 访问。
- [ ] 如果有自行管理的测试 DNS 服务器，请只保存该服务器的地址。连接后确认服务器收到查询。暂停响应 UDP 53 端口上的请求，再从 B 发起新查询。约 8 秒后，B 应显示**已连接 · DNS 响应延迟**并保持连接。恢复响应，再次查询，确认 B 收到响应后提示消失。
- [ ] 在 B 上恢复**默认**设置并重新连接。如果应用提示 DNS 设置错误，请重新保存有效地址并重试。仅凭 HTTPS 请求成功无法判断实际使用了哪台 DNS 服务器。

### 6. 测试空闲连接和自动恢复

在两台设备上安装 0.4.4 版，使用固定代码连接。每项测试前后都在 B 上打开新的 HTTPS 网页。遇到问题时，记录时间、两台设备上的提示、屏幕和省电状态，以及应用显示的频率和重试次数。区分连接始终正常和中断后自动恢复这两种情况。

- [ ] 将两台设备并排放置 10 分钟，期间不下载文件或播放流媒体。确认**上次响应**时间定期更新。再将两台设备的屏幕关闭至少 30 分钟。唤醒设备后，确认无需手动重连即可上网，并查看 B 上的**自动恢复**次数。首次成功恢复连接后才会显示次数。
- [ ] 将 B 移出连接范围，确认 B 显示**正在恢复连接**和 VPN 图标。等待超过两分钟再回到连接范围内，确认 B 使用原有的 DNS 设置自动重连。再短暂关闭 B 的 Wi-Fi，重新开启后检查恢复情况。
- [ ] 在 A 上仅关闭移动数据。显示**正在等待移动数据**时，确认流量没有切换到其他网络。重新开启移动数据，确认 Android 验证 LTE 或 5G 网络后连接自动恢复。
- [ ] 在 A 的 Termux 中按 **Ctrl+C** 停止中继，保持**允许连接**开启。将已安装的 `relay.sh` 重新运行一次，检查连接是否恢复。
- [ ] 在恢复期间点按 B 上的**断开连接**。VPN 图标应消失，B 回到连接范围内后应保持断开。重新连接，再通过 B 的 Android 设置撤销 WGNI 的 VPN 权限，重复测试。
- [ ] 连接期间点按 A 上的**停止允许连接**，确认 B 收到停止信号后也断开。重新连接后将 B 移出连接范围，在 A 上停止允许连接，再用相同代码重新允许连接。B 回到连接范围内时，应检测到会话已变更并停止自动恢复。在 B 上点按**连接**以加入新会话。
- [ ] 在 A 允许连接前，先在 B 上尝试首次连接。确认两分钟后连接超时且 VPN 未运行。另用一次性代码连接，将 B 移出连接范围再移回，确认 B 保持断开。
- [ ] 如果有安装了 0.4.1 版的设备，请与 0.4.4 版设备配对，交换 A、B 角色各测试一次。HTTPS 应能正常使用，混用这两个版本时应停用自动恢复。

### 7. 测试定时共享

在 A 上停止普通中继，再按[共享计时器](../README.md#共享计时器)的步骤操作。测试记录中请勿包含 PIN 码或固定代码。

- [ ] 确认只有 **A · 提供端 → 固定代码** 下提供计时器。启用计时器时，时长为空或无效、PIN 码错误或中继未运行都应阻止共享。
- [ ] 设置以零开头的 8 位 PIN 码。重新打开应用并重启脚本，确认留空可以使用已保存的 PIN 码。使用 `--set-pin` 修改 PIN 码后，确认旧 PIN 码失效，新 PIN 码可用。在应用中删除 PIN 码，确认固定代码仍然保留。
- [ ] 使用 `--timer` 启动中继，取消勾选 **共享计时器**。连接 B 后启动 1 分钟计时器，再延长至 3 分钟。确认超过首次截止时间后 B 仍可打开新网页。缩短至 1 分钟并检查新倒计时。
- [ ] 在到期前点按 **关闭计时器**，确认应用和通知中的倒计时消失。等待原截止时间过去，确认 B 仍保持连接且原中继进程继续运行。再次启动计时器并确认到期后自动停止。
- [ ] 在 Android 12 及以上版本上拒绝授予 **闹钟和提醒** 权限，确认定时共享没有启动。授予权限后返回并再次点按 **允许连接**。
- [ ] 设置 1 分钟，锁定 A，保持 B 断开。计时结束后，确认 A 已停止等待，通知已消失，Termux 重新显示命令提示符，B 无法连接。
- [ ] 设置 3 分钟。在 B 上连接、断开再重新连接，确认 A 的倒计时一直在运行。锁定 A，确认共享仍按原定时间结束。检查 B 是否收到停止信号并关闭 VPN。
- [ ] 再测试一次，让 A 的移动数据在到期时保持关闭。恢复移动数据，检查 A 是否仍处于空闲状态。如果 B 错过了停止信号，请在 B 上点按 **断开连接**。
- [ ] 提前在 A 的通知中点按 **停止允许连接**，确认定时中继退出，其他 Termux 会话仍在运行。启动新的定时会话，确认旧会话到期时，新会话不受影响。
- [ ] 在运行定时中继的 Termux 会话中按 **Ctrl+C**，确认 A 停止允许连接。再次启动定时共享，在 A 上强行停止 WGNI，确认中继退出。
