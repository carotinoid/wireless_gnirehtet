package io.github.gys0821.wgni

import android.content.res.Configuration
import android.text.format.Formatter
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CodedDiagnosticsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val stats = CodedStats(coding = 2, rssi = -66, mtu = 247, tx = 512, rx = 1024,
        high = true, coordinated = true, changes = 3, reason = CodingReason.STRONG)
    private val active = Snapshot(stage = Stage.ACTIVE, transport = Transport.CODED,
        coded = stats, rate = TransferRate(12_500, 31_250))

    @Test fun optionalReadingsSurviveHistoryAndUnknownFieldsAreDiscarded() {
        val legacy = active.copy(coded = null)
        assertFalse(legacy.json().has("coded"))
        assertEquals(legacy, Snapshot.read(legacy.json()))
        val samples = CodingReason.entries.map { stats.copy(reason = it) } + listOf(
            CodedStats(), CodedStats(high = false, coding = 8, rssi = 0, failed = true, split = 5_000_000_000))
        for (sample in samples) {
            val row = active.copy(coded = sample)
            assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
        }
        val raw = active.json()
        raw.getJSONObject("coded").put("coding", 42).put("reason", "UNKNOWN").put("device", "private name")
        val safe = Snapshot.read(raw)
        assertEquals(stats.copy(coding = null, reason = null), safe.coded)
        assertFalse(safe.json().toString().contains("private name"))
    }

    @Test fun ackSavingsAreOptionalAndShownOnlyForBluetoothProviders() {
        val text = LogText(app)
        val legacy = active.copy(traffic = TrafficSample())
        assertFalse(legacy.json().getJSONObject("traffic").has("ackSavedBytes"))
        assertNull(Snapshot.read(legacy.json()).traffic?.ackSavedBytes)
        for (method in listOf(Transport.CLASSIC, Transport.CODED, Transport.AWARE)) {
            for (saved in listOf(0L, 5_000_000_004L)) {
                val row = legacy.copy(transport = method, traffic = TrafficSample(ackSavedBytes = saved))
                val label = app.getString(R.string.diag_ack_savings, saved)
                assertEquals(row, Snapshot.read(JSONObject(row.json().toString())))
                assertEquals(method.isBluetooth, text.readings(row, host = true, live = true).contains(label))
                assertEquals(method.isBluetooth, text.readings(row, host = true).contains(label))
                assertFalse(text.readings(row, host = false).contains(label))
            }
        }
    }

    @Test fun tuningAndFallbackAreAdvisoryAndExportInTheSelectedLanguage() {
        val log = ConnectionLog(app)
        log.record(false, false, LogEvent.CODED_TUNING, snapshot = active)
        val limited = active.copy(coded = stats.copy(coding = 8, reason = CodingReason.PEER,
            high = null, failed = true, split = 17))
        log.record(true, false, LogEvent.CODED_FALLBACK, snapshot = limited)
        val entries = ConnectionLog(app).entries()
        assertEquals(listOf(limited, active), entries.map { it.snapshot })
        assertTrue(entries.all { it.event.advisory && !it.event.terminal && !LogText(app).isIssue(it) })
        for (lang in listOf("en", "ko", "zh-CN")) {
            val context = app.createConfigurationContext(Configuration().apply {
                setLocale(Locale.forLanguageTag(lang))
            })
            val export = LogText(context).export(entries)
            with(context) {
                assertTrue(export.contains(getString(R.string.log_coded_request, 2)))
                assertTrue(export.contains(getString(R.string.log_coded_fallback)))
                assertTrue(export.contains(getString(R.string.diag_coded_request, 8)))
                assertTrue(export.contains(getString(R.string.diag_coded_reason, getString(R.string.coding_peer))))
                assertTrue(export.contains(getString(R.string.diag_coded_hints, getString(R.string.diag_on), 3)))
                assertTrue(export.contains(getString(R.string.diag_coded_limited)))
                assertTrue(export.contains(getString(R.string.diag_coded_rssi, -66)))
                assertTrue(export.contains(getString(R.string.diag_coded_mtu, 247)))
                assertTrue(export.contains(getString(R.string.diag_coded_tx, 512)))
                assertTrue(export.contains(getString(R.string.diag_coded_rx, 1024)))
                assertTrue(export.contains(getString(R.string.diag_coded_split, 17L)))
                assertTrue(export.contains(getString(R.string.diag_coded_rate, 100.0, 250.0)))
            }
        }
    }

    @Test fun liveReadingsDistinguishProviderSplitsAndReceiverPriorityFromPhyChecks() {
        val format = LogText(app)
        val row = active.copy(coded = stats.copy(split = 7))
        val host = format.readings(row, host = true, live = true)
        val guest = format.readings(row, host = false, live = true)
        assertTrue(host.contains(app.getString(R.string.diag_coded_split, 7L)))
        assertFalse(guest.contains(app.getString(R.string.diag_coded_split, 7L)))
        for (label in listOf(R.string.diag_coded_high, R.string.diag_coded_phy)) {
            assertFalse(host.contains(app.getString(label)))
            assertTrue(guest.contains(app.getString(label)))
        }
        val balanced = format.readings(active.copy(coded = stats.copy(high = false)), false)
        assertTrue(balanced.contains(app.getString(R.string.diag_coded_balanced)))
        val unknown = format.readings(active.copy(coded = CodedStats()), false)
        assertFalse(unknown.contains(app.getString(R.string.diag_coded_balanced)))
        assertFalse(unknown.contains("S="))
        assertFalse(unknown.contains("RSSI"))
        assertFalse(unknown.contains("MTU"))
    }

    @Test fun writeHintsFollowTheTransportSpecificStallLimit() {
        val format = LogText(app)
        fun hint(method: Transport, writeMs: Long): String? {
            val row = Snapshot(transport = method, traffic = TrafficSample(writeMs = writeMs))
            return format.hint(ConnectionLog.Entry(1, 1, false, false, LogEvent.STOPPED, null, null, 0,
                snapshot = row))
        }
        assertNull(hint(Transport.CODED, 9_999))
        assertEquals(app.getString(R.string.hint_bt_write), hint(Transport.CODED, 10_000))
        assertEquals(app.getString(R.string.hint_bt_write), hint(Transport.CLASSIC, 5_000))
        assertEquals(app.getString(R.string.hint_write), hint(Transport.AWARE, 5_000))
    }

    @Test fun leOverviewKeepsBytesAndAlsoConvertsTheSampleToDecimalKilobits() {
        val format = LogText(app)
        val bytes = app.getString(R.string.diag_rate, Formatter.formatShortFileSize(app, 12_500),
            Formatter.formatShortFileSize(app, 31_250))
        val bits = app.getString(R.string.diag_coded_rate, 100.0, 250.0)
        val le = format.overview(active)
        assertTrue(le.contains(bytes))
        assertTrue(le.contains(bits))
        assertFalse(format.overview(active.copy(rate = null)).contains(bits))
        val classic = format.overview(active.copy(transport = Transport.CLASSIC, coded = null))
        assertTrue(classic.contains(bytes))
        assertFalse(classic.contains(bits))
    }
}
