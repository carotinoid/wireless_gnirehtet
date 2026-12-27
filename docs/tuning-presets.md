# WGNI Aware 0.6.4 · Transport Presets & Simulator Findings

WGNI Aware 0.6.4 adds transport-specific tuning presets under **Settings → B · Receiver → Presets by transport** (**Wi-Fi Aware**, **Bluetooth Classic**, **Bluetooth LE Coded PHY**).

Every preset was derived by running [`wgni-simulator`](https://github.com/carotinoid/wgni-simulator) across all 6 built-in RF scenarios (`default_apartment`, `two_walls`, `open_field_long_range`, `wifi_aware_multiband_office`, `heavy_concrete_walls`, `too_long`) with surrogate regression optimization (80 trials/scenario/transport) followed by **leave-one-out ablation** and **10-seed multi-fading validation**. Parameters that produced zero measurable gain in a scenario are left at their 0.6.3 defaults.

---

## 1. Wi-Fi Aware Presets

**Effective parameters verified by simulator**: `awareTcpNoDelay` (`tune_s_aware_nodelay`), `nonCodedDownloadSplitBytes` (`tune_s_non_coded_split_bytes`).
*(Heartbeat/stall timeouts and VPN MTU had no positive effect above 0.6.3 defaults across all 6 scenarios.)*

| Preset | Target scenarios | Changed from 0.6.3 default | Characteristics & trade-offs |
| --- | --- | --- | --- |
| **Standard · Low latency (Default)** | `default_apartment`, `two_walls` (2.4/5 GHz), `open_field_long_range`, `wifi_aware_multiband_office` | None (`awareTcpNoDelay=true`, `nonCodedDownloadSplitBytes=0`) | Lowest DNS/Ping latency (`16.6–19.5 ms` DNS, `30.6–36.4 ms` Ping) with full throughput (`32–248 Mbps`). Already optimal for normal Aware links. |
| **Bulk download (Nagle)** | High-speed Aware bulk transfers (`default_apartment`, `wifi_aware_multiband_office`) | `awareTcpNoDelay`: `true` → `false` | `+1.5%` bulk throughput (`248 → 252 Mbps` in apartment, `232 → 236 Mbps` in office), at the cost of `+16–35 ms` interactive DNS/Ping delay. |
| **Wall / band edge (768 B split)** | Fringe 6 GHz (`two_walls`) or heavy-wall 2.4 GHz (`heavy_concrete_walls`, `too_long`) | `nonCodedDownloadSplitBytes`: `0` → `768 B` *(shared with Classic)* | Lowers MPDU error rate and retry delay at signal cliffs (`two_walls` 6 GHz `+1.32` score). Reduces strong-signal peak speed by ~10%. |

---

## 2. Bluetooth Classic Presets

**Effective parameters verified by simulator**: `classicBatchBytes`, `classicCoalesceTenthsMs`, `classicAckGroupMax`, `nonCodedDownloadSplitBytes`.
*(Record max bytes, VPN MTU, and heartbeat/stall timeouts showed no gain over 0.6.3 defaults.)*

| Preset | Target scenarios | Changed from 0.6.3 default | Characteristics & trade-offs |
| --- | --- | --- | --- |
| **Standard (Default)** | Baseline | None (`batch=3942 B`, `coalesce=1.5 ms`, `ackGroup=8`, `split=0 B`) | Balanced 0.6.3 baseline (`~900–911 kbps`, DNS `58–63 ms`, Ping `46–51 ms`). |
| **High throughput (Indoor / Open)** | `default_apartment`, `two_walls`, `open_field_long_range`, `wifi_aware_multiband_office` (`RSSI ≥ -80 dBm`) | `classicBatchBytes`: `3942` → `12288 B`<br>`classicCoalesceTenthsMs`: `15` (`1.5 ms`) → `0` (`0 ms`)<br>`classicAckGroupMax`: `8` → `9` | **+20% throughput** (`911 → 1101 kbps`, score `+9.4`) by cutting RFCOMM framing overhead and removing burst wait. Minimal tail latency cost (`+4.6 ms` DNS, `+1.5 ms` Ping). |
| **Low latency (Interactive)** | Indoor / open web browsing & messaging (`default_apartment`, `two_walls`, `open_field_long_range`, `wifi_aware_multiband_office`) | `classicBatchBytes`: `3942` → `8192 B`<br>`classicCoalesceTenthsMs`: `15` (`1.5 ms`) → `0` (`0 ms`)<br>`classicAckGroupMax`: `8` → `4` | Simultaneously **faster** (`+9%`, `911 → 997 kbps`) and **lower latency** (`-25 ms` DNS `62 → 37 ms`, `-13 ms` Ping `51 → 37 ms`) than 0.6.3 defaults. |
| **Wall edge (768 B split)** | Marginal Classic behind heavy walls (`heavy_concrete_walls`) | `nonCodedDownloadSplitBytes`: `0` → `768 B` *(shared with Aware)* | Improves fringe survival behind concrete walls (`1.3% → 5.9%`, score `+28.5`). Reduces strong-signal speed by ~13%; prefer **LE Coded S=8** for sustained weak links. |

---

## 3. Bluetooth LE Coded PHY Presets

**Effective parameters verified by simulator**: `codedPhy`, `codedTcpMaxBytes`, `codedTcpMinBytes`, `codedQueueMaxKb`, `codedAckGroupMax` (with `codedTcpSplitMode=ADAPTIVE`, `codedQueueAdaptive=true`, `codedAckPriority=true` kept at optimal defaults).
*(TCP trim, queue max packets, queue min KiB, VPN MTU, and heartbeat/stall timeouts had zero improvement over 0.6.3 defaults.)*

| Preset | Target scenarios | Changed from 0.6.3 default | Characteristics & trade-offs |
| --- | --- | --- | --- |
| **Standard S=8 (Default)** | General Long Range | None (`PHY=S=8`, `split=ADAPTIVE 768–1500 B`, `queue=ADAPTIVE 32 KiB`, `ackGroup=4`) | General S=8 baseline (`~70 kbps` good signal, `~51 kbps` heavy walls, `~22 kbps` / 2 disconnects in `too_long`). |
| **Fast range (S=2 · Near / Medium)** | `default_apartment`, `two_walls`, `open_field_long_range`, `wifi_aware_multiband_office` (`BT RSSI ≥ -95 dBm`) | `codedPhy`: `S=8` → `S=2` | **3.4× throughput** (`70.3 → 242.2 kbps`, score `+28.4`) and **-17 ms latency** (`70.5 → 53.1 ms`). Disconnects quickly below `-97 dBm`; switch to an S=8 preset behind thick concrete walls. |
| **Heavy walls (S=8 · High efficiency)** | `heavy_concrete_walls` (2 concrete walls + metal door, `-92.5` to `-102.8 dBm`) | `codedTcpMinBytes`: `768` → `512 B`<br>`codedQueueMaxKb`: `32` → `16 KiB`<br>`codedAckGroupMax`: `4` → `9` | Score `78.2 → 90.0 (+11.8)`, speed `51.2 → 56.2 kbps (+10%)`, DNS p95 `589 → 177 ms (-70%)`, Ping p95 `458 → 181 ms (-60%)`, success `98.8% → 99.6%`. |
| **Extreme range (S=8 · Max survival)** | `too_long` (25 m + 2 reinforced concrete walls, `-98.5` to `-103.9 dBm`) | `codedTcpMaxBytes`: `1500` → `768 B`<br>`codedTcpMinBytes`: `768` → `512 B`<br>`codedQueueMaxKb`: `32` → `12 KiB`<br>`codedAckGroupMax`: `4` → `9` | Score `8.6 → 53.4 (+44.9)`, disconnects **`2 → 0`**, success `93.3% → 97.9%`, speed `22.2 → 28.0 kbps (+26%)`, DNS p95 `2455 → 1126 ms (-54%)`, Ping p95 `1747 → 851 ms (-51%)`. |

---

## 4. Wire Compatibility & Independence

- Presets write directly into existing `SyncTuning` preferences on **B · Receiver** and sync automatically to **A · Provider** using the existing 0.6.3 wire format (`WIRE_VERSION = 1`, 32 bytes).
- Applying a preset in **LE Coded PHY** does not overwrite **Classic** or **Wi-Fi Aware** tuning fields (and vice versa, except `nonCodedDownloadSplitBytes` which is shared between Wi-Fi Aware and Bluetooth Classic).
- Manually editing any effective parameter switches that transport’s preset indicator to **Custom** until a preset or default reset is applied.
