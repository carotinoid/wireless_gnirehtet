package io.github.gys0821.wgni

import android.content.res.Configuration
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
class ClassicDiagnosticsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val scan = Snapshot(stage = Stage.DISCOVERY, transport = Transport.CLASSIC)
    private val locales = listOf("en", "ko", "zh-CN").map { tag ->
        app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
    }

    @Test fun oldDiscoverySummaryDoesNotInventScanOrVisibilityEvidence() {
        val old = JSONObject("""{"found":2,"queried":1,"missed":0,"timedOut":1,
            "matched":false,"reused":false,"late":false}""")
        val restored = Snapshot.read(scan.json().put("classic", old))
        assertEquals(scan.copy(classic = ClassicStats(found = 2, queried = 1, timedOut = 1)), restored)
        val readings = LogText(app).readings(restored, false)
        assertFalse(readings.contains(app.getString(R.string.diag_classic_inquiry, 0, 0, 0)))
        assertFalse(readings.contains(app.getString(R.string.hint_classic_no_start)))
        assertFalse(readings.contains(app.getString(R.string.diag_classic_hidden)))
    }

    @Test fun classicDiscoveryCountersAndAlternatePathsSurviveReopeningAndTranslation() {
        val receiver = scan.copy(classic = ClassicStats(found = 4, queried = 3, requests = 5, started = 4,
            finished = 3, raw = 17, leOnly = 9, filtered = 4, busy = 2, bonded = 1, dials = 2,
            bleScanning = true, bleFound = true, reverseReady = true, reverse = true, remembered = true))
        val provider = scan.copy(classicVisible = true, classic = ClassicStats(host = true, listening = true,
            estimated = true, bleAdvertising = true, bleFailed = true, reverseScans = 3))
        val history = ConnectionLog(app)
        history.record(false, true, LogEvent.CLASSIC_SEARCH, snapshot = receiver)
        history.record(true, true, LogEvent.CLASSIC_VISIBLE, snapshot = provider)
        val entries = ConnectionLog(app).entries().reversed()
        assertEquals(listOf(receiver, provider), entries.map { it.snapshot })
        for (locale in locales) {
            val format = LogText(locale)
            val live = format.readings(receiver, false, live = true)
            val hosting = format.readings(provider, true, live = true)
            val exported = format.export(entries)
            for (line in listOf(
                locale.getString(R.string.diag_classic_inquiry, 5, 4, 3),
                locale.getString(R.string.diag_classic_busy, 2),
                locale.getString(R.string.diag_classic_raw, 17, 9, 4),
                locale.getString(R.string.diag_classic_dials, 1, 2),
                locale.getString(R.string.diag_classic_ble_scanning),
                locale.getString(R.string.diag_classic_ble_found),
                locale.getString(R.string.diag_classic_remembered),
                locale.getString(R.string.diag_classic_reverse_ready),
                locale.getString(R.string.diag_classic_reverse)
            )) {
                assertTrue(live.contains(line))
                assertTrue(exported.contains(line))
            }
            for (line in listOf(
                locale.getString(R.string.diag_classic_listening),
                locale.getString(R.string.diag_classic_estimated_visible),
                locale.getString(R.string.diag_classic_ble_advertising),
                locale.getString(R.string.diag_classic_ble_failed),
                locale.getString(R.string.diag_classic_reverse_scans, 3)
            )) {
                assertTrue(hosting.contains(line))
                assertTrue(exported.contains(line))
            }
            assertFalse(exported.contains(locale.getString(R.string.diag_classic_unmatched)))
            assertFalse(hosting.contains(locale.getString(R.string.diag_classic_search, 0, 0)))
        }
    }

    @Test fun emptyDiscoveryShowsTheMostSpecificAvailableEvidence() {
        val request = ClassicStats(requests = 1)
        val started = request.copy(started = 1)
        val cases = listOf(
            request to R.string.hint_classic_no_start,
            ClassicStats(busy = 1) to R.string.hint_classic_busy,
            started to R.string.hint_classic_no_results,
            started.copy(finished = 1) to R.string.hint_classic_empty,
            started.copy(raw = 3, leOnly = 3) to R.string.hint_classic_le_only,
            started.copy(raw = 3, filtered = 2, leOnly = 1) to R.string.hint_classic_filtered
        )
        for (locale in locales) {
            val format = LogText(locale)
            for ((stats, hint) in cases) {
                val snapshot = scan.copy(classic = stats)
                for (live in listOf(false, true)) {
                    val output = format.readings(snapshot, false, live)
                    assertTrue(output.contains(locale.getString(R.string.diag_classic_search, 0, 0)))
                    assertTrue(output.contains(locale.getString(hint)))
                    assertFalse(output.contains(locale.getString(R.string.diag_classic_unmatched)))
                }
            }
            for (stats in listOf(ClassicStats(host = true), ClassicStats(listening = true),
                ClassicStats(reused = true), ClassicStats(remembered = true), ClassicStats(dials = 1),
                ClassicStats(reverse = true), ClassicStats(reverseReady = true))) {
                val output = format.readings(scan.copy(classic = stats), stats.host)
                assertFalse(output.contains(locale.getString(R.string.diag_classic_unmatched)))
                assertFalse(output.contains(locale.getString(R.string.diag_classic_search, 0, 0)))
            }
        }
    }

    @Test fun androidVisibilityAndGrantEstimatesRemainDistinctInLiveAndRecordedViews() {
        val history = ConnectionLog(app)
        for (visible in listOf(false, true)) for (estimated in listOf(false, true)) {
            val stats = ClassicStats(host = true, estimated = estimated)
            val snapshot = scan.copy(classic = stats, classicVisible = visible)
            history.record(true, false, if (visible) LogEvent.CLASSIC_VISIBLE else LogEvent.CLASSIC_HIDDEN,
                snapshot = snapshot)
            val entry = history.entries().first()
            val id = when {
                estimated && visible -> R.string.diag_classic_estimated_visible
                estimated -> R.string.diag_classic_estimated_hidden
                visible -> R.string.diag_classic_visible
                else -> R.string.diag_classic_hidden
            }
            for (locale in locales) {
                val format = LogText(locale)
                val expected = locale.getString(id)
                assertEquals(expected, format.title(entry))
                assertTrue(format.details(entry).contains(expected))
                assertTrue(format.readings(snapshot, true, live = true).contains(expected))
            }
        }
    }
}
