# WGNI Aware 0.4.4 · Migration from 0.1.0 / 从 0.1.0 迁移

[English](#english) · [简体中文](#简体中文)

## English

**Upgrading from 0.2.0 through 0.4.3 or the 0.5.0 preview?** Skip cleanup. Tap **Disconnect** on B and stop sharing on A. In fixed mode, tap **Stop allowing** on A. Install the 0.4.4 APK signed with the same key over the existing app on both devices. Android accepts this update because the version code is 10, higher than 0.4.3’s 9 and the preview’s 7. Saved codes and DNS settings carry over.

For **regular sharing** without `--timer`, keep the existing relay on A. If it stopped, run the original script once, for example `bash ~/wgni-0.4.2/relay.sh` for 0.4.2. For **any session with `--timer`**, even if you have 0.4.3, stop the old relay with **Ctrl+C**, [extract the 0.4.4 ZIP](#3-extract-the-new-files-on-a) and follow the [sharing timer instructions](../README.md#sharing-timer). No legacy cleanup is needed.

On B, adjust [DNS settings](../README.md#dns-settings) if needed, then connect with a [fixed code](../README.md#fixed-code) or a [one-time code](../README.md#one-time-code). After a successful fixed-code connection, B [tries to reconnect automatically](../README.md#stop-and-reconnect) if the link drops while A still allows connections.

**Migrating from 0.1.0?** Follow the steps below. A shares its mobile connection with B. For 0.4.4, both devices need Android 11 or later and Wi-Fi Aware support. A also needs the 64-bit ARM build of Termux. Keep Termux and its data.

| Device | Remove from 0.1.0 | Install for 0.4.4 |
| --- | --- | --- |
| A | Old WGNI helper, `wgni` command and associated files | WGNI Aware 0.4.4 APK and the relay in `wgni-aware-0.4.4.zip` |
| B | Gnirehtet VPN app used for testing | The same WGNI Aware 0.4.4 APK |

**Check the ZIP name.** The cleanup tool comes with `wgni-aware-0.4.4.zip`. The earlier `wgni-aware-arm64.zip` lacks it. Both `wgni-arm64.zip` and `WGNI-debug.apk` belong to 0.1.0.

### 1. End the old session

1. On A, press **Ctrl+C** in the Termux session running the old relay. You can tap **CTRL** on the extra keys row, then press **C**. If you cannot find the session, run `wgni stop` in another Termux session. Check that `wgni status` reports no active session. If the command is missing, skip it without reinstalling.
2. On A, use the old WGNI helper to stop its local Wi-Fi network. If it is already off, leave it off.
3. On B, open **Settings → VPN → Gnirehtet → Disconnect**. Disable always-on VPN for Gnirehtet if enabled. Leave other VPNs and device management policies intact.
4. On B, open **Developer options → Wireless debugging → Paired devices**. Forget only the pairing with A used for the old WGNI test. Turn off wireless debugging if you enabled it solely for that test. If the old SSID is still in the saved Wi-Fi networks, forget just that entry. Keep other pairings and ADB settings.

### 2. Uninstall the old Android apps

- **A** — Under **Settings → Apps**, uninstall the old WGNI helper (`io.github.gys0821.wgni`). Version 0.4.4 uses the same package name. If you already installed 0.4.4, keep it unless you intend to reinstall it from scratch.
- **B** — Under **Settings → Apps**, uninstall Gnirehtet (`com.genymobile.gnirehtet`). It may have no app drawer icon. If you still use it over USB, you can keep it with its VPN disconnected.
- **Keep Termux installed and leave its storage intact.** Uninstalling it or clearing its storage also deletes other projects, settings and keys.

### 3. Extract the new files on A

Save `wgni-aware-0.4.4.zip` in Downloads. Check for suffixes such as `(1)` if you downloaded multiple copies. In Termux, run the following commands and grant storage access if prompted.

```bash
cd "$HOME"
test -d "$HOME/storage/downloads" || termux-setup-storage
```

Extract the archive in the Termux home directory. Running executables from Downloads can cause permission errors. The `-n` option preserves existing files. If `~/wgni-0.4.4` already exists, inspect and rename that directory before extracting the ZIP. The cleanup tool leaves this directory untouched.

```bash
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.4.4.zip"
cd "$HOME/wgni-0.4.4"
(cd arm64 && sha256sum -c SHA256SUMS)
```

Check for `gnirehtet: OK` before continuing.

### 4. Clean up the old Termux files on A

The 0.1.0 installer included Python. Run `pkg install python` only if you see `python: command not found`. The regular relay runs without Python. The optional sharing timer uses Python to manage the relay.

**Preview the cleanup first.** This command leaves all files in place.

```bash
python "$HOME/wgni-0.4.4/clean-0.1.0.py"
```

Review the listed files under these three paths.

- `$PREFIX/bin/wgni` — old launcher
- `~/.wgni/` — relay, APK, session script and settings
- `~/wgni/` — files extracted from the old ZIP

If the tool reports an active session or a conflict on port `31416`, stop the old relay with **Ctrl+C**. If another program holds the port, identify it before proceeding. The tool never kills processes.

**Run the next commands only after checking the preview.** The `--apply` option deletes the verified 0.1.0 files. The last command previews what remains.

```bash
python "$HOME/wgni-0.4.4/clean-0.1.0.py" --apply
hash -r
python "$HOME/wgni-0.4.4/clean-0.1.0.py"
```

`Verified files: 0` means there are no more files eligible for automatic cleanup. Modified files, custom builds, files installed elsewhere and personal files may remain. Keep the directories even if the tool flags them for review. The new version ignores those paths. Leave `~/.android`, shared packages and Downloads intact.

### 5. Install 0.4.4 on both devices

1. Install the same APK on **both devices**. Use `WGNI-Aware-0.4.4-debug.apk` for a [source build](../README.md#build) or `WGNI-Aware-0.4.4-release.apk` for a release package. Each ZIP includes its APK under `wgni-0.4.4/`. Allow installs from the file manager only if prompted, then revoke the permission.
2. Check that both devices show **WGNI Aware 0.4.4**. Keep Wi-Fi enabled and turn off mobile hotspots and Wi-Fi Direct. The app discovers the other device automatically. Skip manual pairing in Wi-Fi settings.
3. On A, disconnect from any Wi-Fi network and VPN, then open a web page over LTE or 5G. On B, disable mobile data and disconnect from other internet connections for the test. Keep Wi-Fi enabled on both devices.
4. If Wi-Fi Aware is temporarily unavailable, check Wi-Fi, location services, battery saver and other wireless sharing features, then reopen the app. Devices without Wi-Fi Aware support cannot connect. WGNI has no hotspot fallback.

### 6. Connect with a one-time code

To change DNS before connecting, choose **B · Receiver → DNS settings**, select a server and tap **Save**. Both code modes use the same settings. If you [enter a custom DNS server](../README.md#dns-settings) on a private network or in the CGNAT range, make sure A can reach it.

Run the relay **once** in Termux on A and leave that session open.

```bash
bash "$HOME/wgni-0.4.4/relay.sh"
```

1. Select **One-time code** on both devices. On A, tap **A · Provider → Start sharing**. Grant **Nearby devices** on Android 13 or later. On Android 11 and 12, grant **Precise location** and turn on location services.
2. On B, select **B · Receiver**, enter the 16-character code shown on A and tap **Connect**. Grant the same device or location permission and approve the Android VPN request. If setup times out after two minutes, stop both sessions and retry with a new code.
3. Open a fresh HTTPS page and download a file on B. These tests **use mobile data on A**. WGNI does not support `ping`. Version 0.4.4 works without wireless debugging, `wgni pair`, `wgni connect`, `wgni start` or a separate `gnirehtet.apk`.
4. When finished, tap **Disconnect** on both devices and press **Ctrl+C** in Termux on A. Repeat only section 6 for later one-time sessions.

### Verify the installation

| Check | Expected result |
| --- | --- |
| Wi-Fi list | Refresh the list on a third device before starting, while A shows the code, during a transfer and after stopping. No WGNI access point appears. |
| Internet on B | With other internet connections disabled, fresh HTTPS requests succeed only while WGNI is connected. |

Use the [device test checklist](aware-test.md#english) to record results and test idle connections, automatic recovery and the [optional timer](../README.md#sharing-timer) on physical devices running 0.4.4.

## 简体中文

**从 0.2.0 至 0.4.3 或 0.5.0 预览版升级？** 跳过清理步骤。在 B 上点按**断开连接**，再在 A 上结束共享。固定代码模式下，请在 A 上点按**停止允许连接**。在两台设备上用签名相同的 0.4.4 APK 覆盖安装。0.4.4 的内部版本号为 10，高于 0.4.3 的 9 和预览版的 7，因此可以直接升级。已保存的代码和 DNS 设置会保留。

不带 `--timer` 参数时，A 可继续使用原来的普通中继。如果中继已停止，从原安装目录启动一次即可。例如，0.4.2 的启动命令是 `bash ~/wgni-0.4.2/relay.sh`。如需使用 `--timer`，即使已经安装 0.4.3 版，也请按 **Ctrl+C** 停止原中继，[解压 0.4.4 版 ZIP](#3-在-a-上解压新文件)，再按[共享计时器](../README.md#共享计时器)的步骤操作。无需清理旧版文件。

如有需要，在 B 上调整 [DNS 设置](../README.md#dns-设置)，再使用[固定代码](../README.md#固定代码)或[一次性代码](../README.md#一次性代码)连接。用固定代码成功连接后，如果连接意外中断且 A 仍允许连接，B 会[自动尝试重新连接](../README.md#停止共享与重新连接)。

**从 0.1.0 迁移？** 请按以下步骤操作。A 将移动网络共享给 B。使用 0.4.4 时，两台设备都需要运行 Android 11 或更高版本并支持 Wi-Fi Aware。A 还需要 64 位 ARM 版 Termux。请保留 Termux 及其数据。

| 设备 | 要移除的 0.1.0 组件 | 要安装的 0.4.4 组件 |
| --- | --- | --- |
| A | 旧版 WGNI 辅助应用、`wgni` 命令及相关文件 | WGNI Aware 0.4.4 APK 和 `wgni-aware-0.4.4.zip` 中的中继 |
| B | 旧版测试使用的 Gnirehtet VPN 应用 | 与 A 相同的 WGNI Aware 0.4.4 APK |

**请核对 ZIP 文件名。** `wgni-aware-0.4.4.zip` 包含清理工具，较早的 `wgni-aware-arm64.zip` 没有这个工具。`wgni-arm64.zip` 和 `WGNI-debug.apk` 都属于 0.1.0。

### 1. 结束旧连接

1. 在 A 上找到运行旧中继的 Termux 会话，按 **Ctrl+C**。也可以点按附加按键栏的 **CTRL**，再按 **C**。如果找不到该会话，在另一个 Termux 会话中运行 `wgni stop`。用 `wgni status` 确认没有正在运行的会话。如果命令不存在，直接跳过，无需重新安装。
2. 在 A 的旧版 WGNI 辅助应用中关闭本地 Wi-Fi 网络。如果已经关闭，直接跳过。
3. 在 B 上打开**设置 → VPN → Gnirehtet → 断开连接**。如果 Gnirehtet 启用了“始终开启 VPN”，请关闭该选项。保留其他 VPN 和设备管理策略。
4. 在 B 上打开**开发者选项 → 无线调试 → 已配对的设备**，只取消旧版 WGNI 测试时与 A 建立的配对。如果仅为测试开启了无线调试，请将其关闭。如果已保存的 Wi-Fi 网络中仍有旧版 SSID，只移除这一项。保留其他配对和 ADB 设置。

### 2. 卸载旧版 Android 应用

- **A** — 在**设置 → 应用**中卸载旧版 WGNI 辅助应用（`io.github.gys0821.wgni`）。0.4.4 使用相同的包名。如果已安装 0.4.4，只有在需要彻底重装时才将其卸载。
- **B** — 在**设置 → 应用**中卸载 Gnirehtet（`com.genymobile.gnirehtet`）。应用列表中可能看不到它的启动图标。如果仍通过 USB 使用该应用，可以只断开 VPN 并保留应用。
- **请保留 Termux，切勿清除其存储空间。** 卸载或清除存储空间会同时删除其他项目、设置和密钥。

### 3. 在 A 上解压新文件

将 `wgni-aware-0.4.4.zip` 保存到下载目录。如果下载了多次，请检查文件名末尾是否有 `(1)` 等后缀。在 Termux 中运行以下命令，并按提示授予存储访问权限。

```bash
cd "$HOME"
test -d "$HOME/storage/downloads" || termux-setup-storage
```

请解压到 Termux 主目录。直接从下载目录运行可执行文件可能导致权限错误。`-n` 选项会保留已有文件。如果 `~/wgni-0.4.4` 已存在，请先检查目录内容并将其改名，再解压 ZIP。清理工具会保留这个目录。

```bash
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.4.4.zip"
cd "$HOME/wgni-0.4.4"
(cd arm64 && sha256sum -c SHA256SUMS)
```

确认出现 `gnirehtet: OK` 后再继续。

### 4. 清理 A 上旧版 Termux 文件

0.1.0 的安装脚本会安装 Python。只有出现 `python: command not found` 时才需要运行 `pkg install python`。普通中继无需 Python。可选的共享计时器需要使用 Python 管理中继。

**先预览清理结果。** 此命令会保留所有文件。

```bash
python "$HOME/wgni-0.4.4/clean-0.1.0.py"
```

检查以下三个路径中列出的文件。

- `$PREFIX/bin/wgni` — 旧版启动命令
- `~/.wgni/` — 中继、APK、会话管理脚本和设置
- `~/wgni/` — 从旧版 ZIP 解压出的文件

如果工具提示有会话正在运行或端口 `31416` 被占用，请找到旧中继并按 **Ctrl+C** 停止它。如果是其他程序在占用端口，请先查明是哪个程序再继续。清理工具不会强制终止进程。

**核对预览列表后再运行以下命令。** `--apply` 会删除已确认的 0.1.0 文件。最后一条命令会再次预览剩余文件。

```bash
python "$HOME/wgni-0.4.4/clean-0.1.0.py" --apply
hash -r
python "$HOME/wgni-0.4.4/clean-0.1.0.py"
```

如果显示“已确认的文件数：0”，说明已没有可自动清理的文件。修改过的文件、自行构建的程序、安装在其他位置的文件和个人文件可能仍然存在。即使工具提示需要手动检查，也请保留这些目录。新版本不会读取这些路径。请同时保留 `~/.android`、共享软件包和下载目录。

### 5. 在两台设备上安装 0.4.4

1. 在**两台设备**上安装相同的 APK。[从源码构建](../README.md#build)时使用 `WGNI-Aware-0.4.4-debug.apk`，使用发布包时安装 `WGNI-Aware-0.4.4-release.apk`。各自的 ZIP 都在 `wgni-0.4.4/` 目录下包含相应的 APK。仅在系统提示时允许从文件管理器安装应用，并在安装后撤销权限。
2. 确认两台设备均显示 **WGNI Aware 0.4.4**。保持 Wi-Fi 开启，关闭移动热点和 Wi-Fi 直连。应用会自动发现对方，无需在 Wi-Fi 设置中手动配对。
3. 在 A 上断开已连接的 Wi-Fi 网络和 VPN，确认能通过 LTE 或 5G 打开网页。测试时，请关闭 B 的移动数据并断开其他互联网连接。两台设备都要保持 Wi-Fi 开启。
4. 如果 Wi-Fi Aware 暂时不可用，请检查 Wi-Fi、定位服务、省电模式和其他无线共享功能，然后重新打开应用。如果设备不支持 Wi-Fi Aware，就无法建立连接。WGNI 不会切换到普通热点。

### 6. 用一次性代码连接

如需更改 DNS，请在连接前选择 **B · 接收端 → DNS 设置**，选择服务器并点按**保存**。两种代码模式共用同一套设置。[自定义 DNS 服务器](../README.md#dns-设置)使用私有地址或 CGNAT 地址时，请确保 A 能访问该服务器。

请在 A 的 Termux 中启动中继，**只运行一次**并保持会话开启。

```bash
bash "$HOME/wgni-0.4.4/relay.sh"
```

1. 两台设备都选择**一次性代码**。在 A 上点按 **A · 提供端 → 开始共享**。Android 13 及以上版本需要授予**附近的设备**权限，Android 11 和 12 需要授予**精确位置**权限并开启定位服务。
2. 在 B 上选择 **B · 接收端**，输入 A 显示的 16 位代码，点按**连接**。按提示授予附近设备或位置权限，并批准 Android 的 VPN 连接请求。如果两分钟后连接超时，请在两台设备上结束会话，再用新代码重试。
3. 在 B 上打开新的 HTTPS 网页并下载文件。测试会**消耗 A 的移动数据**。WGNI 不支持 `ping`。0.4.4 无需无线调试、`wgni pair`、`wgni connect`、`wgni start` 或单独的 `gnirehtet.apk`。
4. 测试结束后，在两台设备上点按**断开连接**，然后在 A 的 Termux 中按 **Ctrl+C**。以后使用一次性代码时只需重复第 6 节。

### 验证安装结果

| 检查项目 | 预期结果 |
| --- | --- |
| Wi-Fi 列表 | 在启动前、A 显示代码时、传输期间和结束后，用第三台设备刷新列表。各阶段都没有出现 WGNI 接入点。 |
| B 的互联网连接 | 断开其他互联网连接后，只有在 WGNI 已连接时，新的 HTTPS 请求才会成功。 |

请使用[真机测试清单](aware-test.md#简体中文)记录结果，并在运行 0.4.4 的真机上验证空闲时的连接保持、自动恢复和可选的[共享计时器](../README.md#共享计时器)。
