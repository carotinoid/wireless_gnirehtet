# WGNI Aware 0.5.0 · Migration from 0.1.0

**Upgrading from 0.2.0–0.4.4 or the earlier 0.5.0 preview?** Skip the 0.1.0 cleanup. Tap **Disconnect** on B and stop sharing on A. In fixed mode, tap **Stop allowing** on A. Install the new 0.5.0 APK signed with the same key over both existing apps to keep saved codes, the relay PIN and DNS settings. Check the version code when the version name is ambiguous. This build uses version code **11**. The earlier 0.5.0 preview used **7** and 0.4.4 used **10**.

Stop the old relay on A with **Ctrl+C** and [extract the 0.5.0 ZIP](#3-extract-the-new-files-on-a) to install the English Termux scripts. If you used the preview, rename any existing `~/wgni-0.5.0` directory before extracting.

- For regular sharing, run `bash ~/wgni-0.5.0/relay.sh`.
- For **Use --timer relay**, follow the [sharing timer instructions](../README.md#sharing-timer).
- On each device, tap the gear to open **Settings**. Choose **System default**, **English**, **Simplified Chinese** or **Korean**. See [language settings](../README.md#language-settings).
- Adjust [DNS settings](../README.md#dns-settings) on B if needed, then connect with a [fixed code](../README.md#fixed-code) or [one-time code](../README.md#one-time-code). After a successful fixed-code connection, B [tries to reconnect automatically](../README.md#stop-and-reconnect) if the link drops while A still allows connections.

**Migrating from 0.1.0?** Follow the steps below. A shares internet access with B. For 0.5.0, both devices need Android 11 or later and Wi-Fi Aware support. A also needs the 64-bit ARM build of Termux. Keep Termux and its data.

| Device | Remove from 0.1.0 | Install for 0.5.0 |
| --- | --- | --- |
| A | Old WGNI helper, `wgni` command and associated files | WGNI Aware 0.5.0 APK and the relay in `wgni-aware-0.5.0.zip` |
| B | Gnirehtet VPN app used for testing | The same WGNI Aware 0.5.0 APK |

**Check the ZIP name.** The cleanup tool comes with `wgni-aware-0.5.0.zip`. The earlier `wgni-aware-arm64.zip` lacks it. Both `wgni-arm64.zip` and `WGNI-debug.apk` belong to 0.1.0.

## 1. End the old session

1. On A, press **Ctrl+C** in the Termux session running the old relay. You can tap **CTRL** on the extra keys row, then press **C**. If you cannot find the session, run `wgni stop` in another Termux session. Check that `wgni status` reports no active session. If the command is missing, skip it without reinstalling.
2. On A, use the old WGNI helper to stop its local Wi-Fi network. If it is already off, leave it off.
3. On B, open **Settings → VPN → Gnirehtet → Disconnect**. Disable always-on VPN for Gnirehtet if enabled. Leave other VPNs and device management policies intact.
4. On B, open **Developer options → Wireless debugging → Paired devices**. Forget only the pairing with A used for the old WGNI test. Turn off wireless debugging if you enabled it solely for that test. If the old SSID is still in the saved Wi-Fi networks, forget just that entry. Keep other pairings and ADB settings.

## 2. Uninstall the old Android apps

- **A** — Under **Settings → Apps**, uninstall the old WGNI helper (`io.github.gys0821.wgni`). Version 0.5.0 uses the same package name. If you already installed WGNI Aware 0.2.0 or later, keep it and follow the upgrade instructions above.
- **B** — Under **Settings → Apps**, uninstall Gnirehtet (`com.genymobile.gnirehtet`). It may have no app drawer icon. If you still use it over USB, you can keep it with its VPN disconnected.
- **Keep Termux installed and leave its storage intact.** Uninstalling it or clearing its storage also deletes other projects, settings and keys.

## 3. Extract the new files on A

Save the current build’s `wgni-aware-0.5.0.zip` in Downloads. The preview ZIP may have the same name. Check for suffixes such as `(1)` if you downloaded multiple copies. In Termux, run the following commands and grant storage access if prompted.

```bash
cd "$HOME"
test -d "$HOME/storage/downloads" || termux-setup-storage
```

Extract the archive in the Termux home directory. Running executables from Downloads can cause permission errors. The `-n` option preserves existing files. If `~/wgni-0.5.0` already exists, inspect and rename that directory before extracting the ZIP. The cleanup tool leaves this directory untouched.

```bash
pkg install unzip
cd "$HOME"
unzip -n "$HOME/storage/downloads/wgni-aware-0.5.0.zip"
cd "$HOME/wgni-0.5.0"
(cd arm64 && sha256sum -c SHA256SUMS)
```

Check for `gnirehtet: OK` before continuing.

## 4. Clean up the old Termux files on A

The 0.1.0 installer included Python. Run `pkg install python` only if you see `python: command not found`. The regular relay runs without Python. The optional sharing timer uses Python to manage the relay.

**Preview the cleanup first.** This command leaves all files in place.

```bash
python "$HOME/wgni-0.5.0/clean-0.1.0.py"
```

Review the listed files under these three paths.

- `$PREFIX/bin/wgni` — old launcher
- `~/.wgni/` — relay, APK, session script and settings
- `~/wgni/` — files extracted from the old ZIP

If the tool reports an active session or a conflict on port `31416`, stop the old relay with **Ctrl+C**. If another program holds the port, identify it before proceeding. The tool never kills processes.

**Run the next commands only after checking the preview.** The `--apply` option deletes the verified 0.1.0 files. The last command previews what remains.

```bash
python "$HOME/wgni-0.5.0/clean-0.1.0.py" --apply
hash -r
python "$HOME/wgni-0.5.0/clean-0.1.0.py"
```

`Verified files: 0` means there are no more files eligible for automatic cleanup. Modified files, custom builds, files installed elsewhere and personal files may remain. Keep the directories even if the tool flags them for review. The new version ignores those paths. Leave `~/.android`, shared packages and Downloads intact.

## 5. Install 0.5.0 on both devices

1. Install the same APK on **both devices**. Open `wgni-0.5.0/` in the ZIP and use the included APK. A [source build](../README.md#build) includes `WGNI-Aware-0.5.0-debug.apk`. A local release build uses `WGNI-Aware-0.5.0-release.apk`. Allow installs from the file manager only if prompted, then revoke the permission.
2. Check that both devices show **WGNI Aware 0.5.0**. Tap the gear on each device to [choose a language](../README.md#language-settings). Keep Wi-Fi enabled and turn off mobile hotspots and Wi-Fi Direct. The app discovers the other device automatically. Skip manual pairing in Wi-Fi settings.
3. On A, use validated mobile data or an internet-capable VPN as WGNI’s default network. Wi-Fi alone is unsupported. To [share a VPN](../README.md#connect-the-devices), include both WGNI and Termux. On B, disable mobile data and disconnect from other internet connections for the test. Keep Wi-Fi enabled on both devices.
4. If Wi-Fi Aware is temporarily unavailable, check Wi-Fi, location services, battery saver and other wireless sharing features, then reopen the app. Devices without Wi-Fi Aware support cannot connect. WGNI has no hotspot fallback.

## 6. Connect with a one-time code

Before connecting, open **Settings → DNS settings** on B, or tap the **DNS settings** shortcut under **B · Receiver**. Choose a server and tap **Save**. Both code modes use the same settings. If you [enter a custom DNS server](../README.md#dns-settings) on a private network or in the CGNAT range, make sure A can reach it.

Run the relay **once** in Termux on A and leave that session open.

```bash
bash "$HOME/wgni-0.5.0/relay.sh"
```

1. Select **One-time code** on both devices. On A, tap **A · Provider → Start sharing**. Grant **Nearby devices** on Android 13 or later. On Android 11 and 12, grant **Precise location** and turn on location services.
2. On B, select **B · Receiver**, enter the 16-character code shown on A and tap **Connect**. Grant the same device or location permission and approve the Android VPN request. If setup times out after two minutes, stop both sessions and retry with a new code.
3. Open a fresh HTTPS page and download a file on B. For VPN sharing, verify the expected public IP or an authorized internal site from B. Mobile data charges may apply on A. WGNI does not support `ping`. Version 0.5.0 works without wireless debugging, `wgni pair`, `wgni connect`, `wgni start` or a separate `gnirehtet.apk`.
4. When finished, tap **Disconnect** on both devices and press **Ctrl+C** in Termux on A. Repeat only section 6 for later one-time sessions.

## Verify the installation

| Check | Expected result |
| --- | --- |
| Wi-Fi list | Refresh the list on a third device before starting, while A shows the code, during a transfer and after stopping. No WGNI access point appears. |
| Internet on B | With other internet connections disabled, fresh HTTPS requests succeed only while WGNI is connected. |
| [Connection log](../README.md#connection-log) | Tap **Log** on each device. **History** shows recent connection events. **Diagnostics** shows the current status and the most recent issue, if any. |

Use the [device test checklist](aware-test.md) to record results and test idle connections, automatic recovery and the [optional timer](../README.md#sharing-timer) on physical devices running 0.5.0.
