# WGNI Aware 0.4.2

[English](#english) · [简体中文](#简体中文) · [Build from source / 从源码构建](#build)

Share device A’s LTE or 5G connection with device B over an encrypted Wi-Fi Aware link.

通过加密的 Wi-Fi Aware 直连，让设备 B 使用设备 A 的 LTE 或 5G 网络上网。

```mermaid
flowchart LR
    B["B · Local VPN<br/>本地 VPN"] <-->|"Wi-Fi Aware"| A["A · WGNI"]
    A <-->|"127.0.0.1:31416"| R["A · Termux relay<br/>Termux 中继"]
    R <-->|"LTE / 5G"| S["Internet<br/>互联网"]
```

## English

[How it works and packet flow](docs/how-it-works.md) · [Migration guide](docs/clean-install.md#english) · [Device test checklist](docs/aware-test.md#english)

Both devices need **Android 11 or later** and **Wi-Fi Aware** support. Leave Wi-Fi on. WGNI finds the other device directly, without creating a hotspot or broadcasting an SSID. You can skip the Wi-Fi network list. No root access, wireless debugging or separate Gnirehtet APK is required.

| Device | What to install | What it does |
| --- | --- | --- |
| **A · Provider** | WGNI Aware 0.4.2 APK, [Termux](https://f-droid.org/packages/com.termux/) and the relay in `wgni-aware-0.4.2.zip` | Opens connections through the relay using A’s mobile data. Requires 64-bit ARM. Check that `uname -m` in Termux prints `aarch64`. |
| **B · Receiver** | The same APK as A | Sends IPv4 TCP and UDP traffic to A through a local Android VPN. |

**Share codes only with trusted devices.** B can reach private and carrier-grade NAT (CGNAT) destinations on any TCP or UDP port accessible to A’s relay. Internet traffic uses A’s mobile data.

### Install or update

**Upgrading from 0.2.0–0.4.1 or the 0.5.0 preview?** Disconnect B and stop sharing on A. Install the 0.4.2 APK signed with the same key over the existing app on both devices. Keep the existing relay, saved codes and DNS settings. For 0.1.0, follow the [migration guide](docs/clean-install.md#english) first.

1. Install the same `WGNI-Aware-0.4.2-release.apk` or [locally built](#build) `WGNI-Aware-0.4.2-debug.apk` on both devices. The relay ZIP includes the matching APK. GitHub’s **Code → Download ZIP** contains only source files.
2. On A, install Termux, save `wgni-aware-0.4.2.zip` in Downloads and run this command in Termux. Grant file access when prompted.

   ```sh
   test -d "$HOME/storage/downloads" || termux-setup-storage
   ```

3. Extract the ZIP into the Termux home directory on A and start the relay there. Running it from shared storage can cause permission errors.

   ```sh
   pkg install unzip
   cd "$HOME"
   unzip -n "$HOME/storage/downloads/wgni-aware-0.4.2.zip"
   bash "$HOME/wgni-0.4.2/relay.sh"
   ```

Leave Termux open after `gnirehtet: OK` and **Starting relay** appear. The prompt returns when the relay stops. Run only one instance.

### Connect the devices

Keep the devices nearby. Leave Wi-Fi enabled on both, disconnect from access points and turn off hotspots, Wi-Fi Direct and other VPNs. Check that A can open a web page over LTE or 5G. For the first test, disable B’s mobile data so you can verify the shared connection.

Grant **Nearby devices** access on Android 13 and later. On Android 11 and 12, grant **Precise location** and turn on Location services. Select **A · Provider** on A and **B · Receiver** on B. Choose the same mode on both devices.

#### One-time code

1. Select **One-time code** on both devices. Tap **Start sharing** on A.
2. Enter A’s 16-character code on B, tap **Connect** and approve the VPN request. If setup takes more than two minutes, stop on both devices and try again with a new code.
3. When B shows **Connected**, open a fresh HTTPS page on B. WGNI filters ICMP, loopback traffic and fragmented IPv4 packets, so `ping` cannot verify the connection.

#### Fixed code

1. On A, select **Fixed code → Set code → Generate → Save**. Tap **Show** to read the code. You can also enter 16 letters or digits from A–Z and 0–9. The app ignores spaces and letter case.
2. On B, select **Fixed code → Set code**. Enter the same code and tap **Save**. Android Keystore protects the key used to encrypt each role’s code with AES-GCM.
3. With the relay running, tap **Allow connections** on A. A waits without an idle timeout and accepts one receiver at a time. Tap **Connect** on B, approve the VPN if prompted and open a new HTTPS page. The first connection attempt has a two-minute timeout.

To revoke a shared code, tap **Stop allowing → Change** on A and save a new code. Update only trusted receivers. **Delete** clears the code for the selected role on the current device.

#### DNS settings

Before connecting on B, open **DNS settings**. Choose **Default** (`8.8.8.8`), Google, Cloudflare, Quad9, AdGuard or **Custom** and tap **Save**. For custom DNS, enter one or two IPv4 addresses reachable from A. Private and CGNAT resolvers require 0.4.1 or later on both devices.

If B shows **DNS response delayed**, eight seconds have passed without a reply to a standard UDP DNS query. Check A’s mobile connection and B’s DNS selection. WGNI keeps the VPN open. Disconnect B to change the settings.

### Stop and reconnect

- **End sharing.** In one-time mode, tap **Disconnect**. In fixed mode, tap **Stop allowing** on A. Press **Ctrl+C** in Termux on A to stop the relay.
- **Pause only B.** In fixed mode, tap **Disconnect** on B. A returns to standby. Tap **Connect** on B when you want to resume.
- **Recover a dropped connection.** With 0.4.2 on both devices, WGNI checks idle links using `PING` and `PONG`. After an unexpected interruption in fixed mode, B keeps its VPN and DNS settings and retries while the same session is available. Tap **Disconnect** to use B’s own network. One-time mode requires a new code.
- **Restart the relay.** Run `bash "$HOME/wgni-0.4.2/relay.sh"` on A, or use the original installation directory if you kept an older relay.

### Troubleshooting

Check the diagnostic line on **both devices** before retrying. Keep the pairing code private. The [test checklist](docs/aware-test.md#english) covers all diagnostics and the [protocol guide](docs/how-it-works.md#english) explains how sessions recover.

| Diagnostic | What to check |
| --- | --- |
| `RELAY_CONNECT`, `RELAY_ID` | Verify that the Termux relay is running on A. |
| `VPN_PROTECT`, `VPN_START` | Check VPN permission on B and close other VPNs. |
| `DNS_CONFIG` | Save valid IPv4 addresses or select **Default** on B. |
| `HEARTBEAT` | The peer missed three checks. Check distance, screen state and battery saving on both devices. |
| `DATA_LOST` | The wireless path closed. Check the other device for the original error. |

## 简体中文

[工作原理与数据包流程图](docs/how-it-works.md) · [迁移指南](docs/clean-install.md#简体中文) · [真机测试清单](docs/aware-test.md#简体中文)

两台设备都需要运行 **Android 11 或更高版本**，并支持 **Wi-Fi Aware**。请保持 Wi-Fi 开启。WGNI 会直接查找另一台设备，无需创建热点、广播 SSID 或在 Wi-Fi 列表中选择网络。无需 root 权限、无线调试或单独安装 Gnirehtet APK。

| 设备 | 需要安装的内容 | 用途 |
| --- | --- | --- |
| **A · 提供端** | WGNI Aware 0.4.2 APK、[Termux](https://f-droid.org/packages/com.termux/) 和 `wgni-aware-0.4.2.zip` 中的中继程序 | 通过中继程序使用 A 的移动数据上网。A 需要 64 位 ARM 架构，在 Termux 中运行 `uname -m` 应显示 `aarch64`。 |
| **B · 接收端** | 与 A 相同的 APK | 通过 Android 本地 VPN 将 IPv4 TCP 和 UDP 流量发送到 A。 |

**请只与可信设备共享代码。** B 可以访问 A 的中继程序能访问的私有网络和运营商级 NAT（CGNAT）地址，支持所有 TCP 和 UDP 端口。上网会消耗 A 的移动数据流量。

### 安装或更新

**如果已安装 0.2.0 至 0.4.1 版或 0.5.0 预览版**，请先在 B 上断开连接，在 A 上停止共享，再在两台设备上用签名相同的 0.4.2 APK 覆盖安装。原来的中继程序、已保存的代码和 DNS 设置均可保留。使用 0.1.0 版的用户请先阅读[迁移指南](docs/clean-install.md#简体中文)。

1. 在两台设备上安装相同的 `WGNI-Aware-0.4.2-release.apk` 或[自行构建](#build)的 `WGNI-Aware-0.4.2-debug.apk`。中继压缩包内也有对应的 APK。GitHub 的 **Code → Download ZIP** 只包含源码。
2. 在 A 上安装 Termux，将 `wgni-aware-0.4.2.zip` 保存到下载目录。在 Termux 中运行以下命令，并按提示授予文件访问权限。

   ```sh
   test -d "$HOME/storage/downloads" || termux-setup-storage
   ```

3. 在 A 的 Termux 主目录中解压并启动中继程序。直接从共享存储运行可能会遇到权限错误。

   ```sh
   pkg install unzip
   cd "$HOME"
   unzip -n "$HOME/storage/downloads/wgni-aware-0.4.2.zip"
   bash "$HOME/wgni-0.4.2/relay.sh"
   ```

看到 `gnirehtet: OK` 和 **正在启动中继程序** 后，请保持 Termux 运行。中继程序停止后才会重新显示命令提示符。请只启动一个实例。

### 连接设备

将两台设备靠近。保持 Wi-Fi 开启，断开已连接的 Wi-Fi 网络，并关闭热点、Wi-Fi 直连和其他 VPN。确认 A 能通过 LTE 或 5G 打开网页。首次测试时，请关闭 B 的移动数据，以便确认 B 使用的是共享连接。

Android 13 及以上版本需要授予 **附近的设备** 权限。Android 11 和 12 需要授予 **精确位置** 权限并开启定位服务。在 A 上选择 **A · 提供端**，在 B 上选择 **B · 接收端**。两台设备请选择相同的代码模式。

#### 一次性代码

1. 两台设备都选择 **一次性代码**。在 A 上点按 **开始共享**。
2. 在 B 上输入 A 显示的 16 位代码，点按 **连接** 并批准 VPN 连接请求。如果两分钟内未能连接，请在两台设备上停止连接，再用新代码重试。
3. B 显示 **已连接** 后，在 B 上打开一个未缓存的 HTTPS 网页。WGNI 会过滤 ICMP、回环流量和 IPv4 分片，因此无法使用 `ping` 验证连接。

#### 固定代码

1. 在 A 上依次选择 **固定代码 → 设置代码 → 随机生成 → 保存**，再点按 **查看** 读取代码。也可以手动输入由 A–Z 和 0–9 组成的 16 位代码。输入时不区分大小写，空格会被忽略。
2. 在 B 上选择 **固定代码 → 设置代码**，输入相同代码后点按 **保存**。应用使用 Android Keystore 保护的密钥，通过 AES-GCM 分别加密各角色的代码。
3. 确认中继程序正在运行，在 A 上点按 **允许连接**。A 可以一直待机，每次只接受一台设备连接。在 B 上点按 **连接**，按提示批准 VPN 请求并打开一个新的 HTTPS 网页。首次连接的超时时间为两分钟。

如需撤销已共享的代码，请在 A 上依次点按 **停止允许连接 → 修改**，保存新代码，并仅在可信的接收端更新代码。**删除** 只会清除当前设备上所选角色的代码。

#### DNS 设置

连接前，在 B 上打开 **DNS 设置**，选择 **默认**（`8.8.8.8`）、Google、Cloudflare、Quad9、AdGuard 或 **自定义**，然后点按 **保存**。自定义时请输入一到两个 A 可以访问的 DNS 服务器 IPv4 地址。使用私有网络或 CGNAT 地址时，两台设备上的应用都需要更新至 0.4.1 或更高版本。

如果 B 显示 **DNS 响应延迟**，说明发出标准 UDP DNS 查询后，已有 8 秒未收到响应。请检查 A 的移动网络和 B 的 DNS 设置。此时 VPN 仍保持连接。如需更改设置，请先在 B 上断开连接。

### 停止共享与重新连接

- **结束共享。** 使用一次性代码时，点按 **断开连接**。使用固定代码时，在 A 上点按 **停止允许连接**。最后在 A 的 Termux 中按 **Ctrl+C** 停止中继程序。
- **仅暂停 B 的连接。** 使用固定代码时，在 B 上点按 **断开连接**。A 会恢复待机。需要再次上网时，在 B 上点按 **连接**。
- **恢复意外中断的连接。** 两台设备都运行 0.4.2 版时，WGNI 会通过 `PING` 和 `PONG` 检查空闲链路。使用固定代码时，如果连接意外中断，B 会保留 VPN 和 DNS 设置并尝试恢复原会话。如需使用 B 自己的网络，请点按 **断开连接**。使用一次性代码时，需要用新代码重新连接。
- **重启中继程序。** 在 A 上运行 `bash "$HOME/wgni-0.4.2/relay.sh"`。如果保留了旧版中继程序，请从原安装目录启动。

### 故障排查

重试前请查看 **两台设备** 上的诊断信息，并妥善保管连接代码。[真机测试清单](docs/aware-test.md#简体中文)列出了所有诊断代码，[工作原理](docs/how-it-works.md#简体中文)介绍了会话恢复过程。

| 诊断代码 | 检查方法 |
| --- | --- |
| `RELAY_CONNECT`、`RELAY_ID` | 确认 A 的 Termux 中继程序正在运行。 |
| `VPN_PROTECT`、`VPN_START` | 检查 B 上的 VPN 权限并关闭其他 VPN。 |
| `DNS_CONFIG` | 在 B 上保存有效的 IPv4 地址或选择 **默认**。 |
| `HEARTBEAT` | 对端连续三次未响应。检查两台设备间的距离、屏幕状态和省电设置。 |
| `DATA_LOST` | 无线通道已断开。请同时查看另一台设备上的错误信息，查找原因。 |

<a id="build"></a>

## Build from source · 从源码构建

Run these commands at the repository root on Linux x86-64. Install JDK 17, the Android SDK command-line tools, Rustup, Git, Python 3.10+, Bash, curl, zip and unzip. Set `ANDROID_HOME` to the Android SDK directory.

请在 Linux x86-64 环境的仓库根目录下运行以下命令。先安装 JDK 17、Android SDK 命令行工具、Rustup、Git、Python 3.10 或更高版本、Bash、curl、zip 和 unzip。将 `ANDROID_HOME` 设为 Android SDK 所在目录。

```sh
sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.3.13750724"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724"
rustup toolchain install 1.85.1
export RUSTUP_TOOLCHAIN=1.85.1
rustup target add aarch64-linux-android
bash scripts/package.sh
(cd dist && sha256sum -c SHA256SUMS-0.4.2)
```

| Output / 构建产物 | Use / 用途 |
| --- | --- |
| `dist/WGNI-Aware-0.4.2-debug.apk` | Install on both devices / 在两台设备上安装 |
| `dist/wgni-aware-0.4.2.zip` | Relay for A, APK, guides and licenses / 供 A 使用的中继程序、APK、指南和许可证 |
| `dist/SHA256SUMS-0.4.2` | SHA-256 checksums for both files / 两个文件的 SHA-256 校验值 |

The package script signs the APK with a local debug key. Keep the same key for in-place updates. To build just the debug APK, run the [apk workflow](https://github.com/gys0821/wireless_gnirehtet/actions/workflows/apk.yml) in GitHub Actions and download the `wgni-aware-apk` artifact.

打包脚本使用本地调试密钥签署 APK。覆盖安装时需要使用相同的密钥。如果只需要调试版 APK，可在 GitHub Actions 中运行 [apk 工作流](https://github.com/gys0821/wireless_gnirehtet/actions/workflows/apk.yml)，然后下载 `wgni-aware-apk` 构建产物。

### Tests · 测试

```sh
./gradlew :aware:assembleDebug :aware:testDebugUnitTest :aware:lintDebug
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk
bash tests/host/run.sh
```

Run the Android and host tests in sequence because both use local port `31416`. The cleanup tests require the original `dist/wgni-arm64.zip`.

请依次运行 Android 测试和主机测试，两者都会使用本地端口 `31416`。清理工具测试需要原版 `dist/wgni-arm64.zip`。

### Credits · 致谢

- [Genymobile/gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6) — Rust relay / Rust 中继程序 · Copyright (C) 2017 Genymobile · Apache-2.0
- [AlphaBs/termux-gnirehtet](https://github.com/AlphaBs/termux-gnirehtet) — Reference for running the relay in Termux / 在 Termux 中运行中继程序的参考项目
