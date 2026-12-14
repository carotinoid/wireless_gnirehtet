package io.github.gys0821.wgni

import android.os.Looper
import android.text.format.DateUtils
import android.view.View
import android.widget.TextView
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LinkDetailsUiTest {
    private val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    private val activity = controller.get()
    private val timing = activity.findViewById<TextView>(R.id.link_timing)
    private val details = activity.findViewById<TextView>(R.id.link_details)
    private val toggle = activity.findViewById<TextView>(R.id.toggle)
    private val main get() = shadowOf(Looper.getMainLooper())

    @After fun reset() {
        controller.pause().stop().destroy()
        Link.listener = null
        Link.show(R.string.idle)
    }

    @Test fun providerShowsReportedChannelsOnlyForCurrentPeer() {
        Link.show(R.string.connecting, true, fixed = true)
        Link.updateFrequencies(listOf(0, 2437, 2437, 5180))
        assertEquals(View.GONE, details.visibility)
        Link.show(R.string.active, true, fixed = true)
        assertEquals(listOf(2437, 5180), Link.frequencies)
        assertTrue(details.text.contains("2.4 GHz (2437 MHz)"))
        assertTrue(details.text.contains("5 GHz (5180 MHz)"))
        Link.updateFrequencies(listOf(5955))
        assertTrue(details.text.contains("6 GHz (5955 MHz)"))
        assertFalse(details.text.contains("5180"))
        Link.show(R.string.fixed_restarting, true, fixed = true)
        assertTrue(Link.frequencies.isEmpty())
        assertEquals(View.GONE, timing.visibility)
        Link.show(R.string.fixed_waiting, true, fixed = true)
        Link.show(R.string.active, true, fixed = true)
        assertEquals(View.GONE, details.visibility)
        assertTrue(details.text.isEmpty())
    }

    @Test fun receiverCanStopDuringRecoveryAndSeesNewChannelOnSuccess() {
        Link.show(R.string.active, false, fixed = true)
        Link.lastResponse = { 1500L }
        Link.updateFrequencies(listOf(5180))
        Link.show(R.string.recovering, false, diagnostic = "B · DATA_LOST", fixed = true)
        assertEquals(View.GONE, timing.visibility)
        assertEquals(View.GONE, details.visibility)
        assertTrue(Link.frequencies.isEmpty())
        assertNull(Link.lastResponse)
        assertTrue(toggle.isEnabled)
        assertEquals(activity.getString(R.string.stop), toggle.text)
        Link.updateFrequencies(listOf(2412))
        Link.show(R.string.active, false, fixed = true)
        Link.updateRecovery(1, "B · DATA_LOST")
        assertTrue(details.text.contains("2412 MHz"))
        assertTrue(details.text.contains(activity.getString(R.string.link_recoveries, 1)))
        assertTrue(details.text.contains("B · DATA_LOST"))
        val since = Link.activeSince
        main.idleFor(Duration.ofSeconds(2))
        Link.show(R.string.dns_delay, false, fixed = true)
        assertEquals(since, Link.activeSince)
        assertTrue(details.text.contains("2412 MHz"))
        assertTrue(details.text.contains("B · DATA_LOST"))
        Link.show(R.string.idle)
        Link.updateFrequencies(listOf(2437))
        Link.updateRecovery(2, "B · PEER_READ")
        assertTrue(Link.frequencies.isEmpty())
        assertEquals(0, Link.recoveries)
        assertNull(Link.recoveryReason)
        assertNull(Link.activeSince)
        assertTrue(details.text.isEmpty())
        assertTrue(timing.text.isEmpty())
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun chineseLocaleShowsTranslatedControlsAndLinkDetails() {
        activity.findViewById<View>(R.id.receiver).performClick()
        assertEquals("连接", toggle.text)
        assertEquals("DNS 设置", activity.findViewById<TextView>(R.id.dns_edit).text)
        Link.lastResponse = { 3500L }
        Link.show(R.string.active, false)
        assertEquals("断开连接", toggle.text)
        assertTrue(timing.text.contains("3 秒前"))
    }

    @Test fun timingOnlyPollsWhileResumedAndActive() {
        var calls = 0
        Link.show(R.string.connecting, false)
        Link.lastResponse = { calls++; 3500L }
        Link.show(R.string.active, false)
        assertEquals(View.VISIBLE, timing.visibility)
        assertEquals(activity.getString(R.string.link_response, DateUtils.formatElapsedTime(0), 3), timing.text.toString())
        val original = timing.text.toString()
        main.idleFor(Duration.ofSeconds(2))
        assertNotEquals(original, timing.text.toString())
        controller.pause()
        val paused = calls
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(paused, calls)
        controller.resume()
        assertTrue(calls > paused)
        Link.show(R.string.waiting, false)
        val waiting = calls
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(waiting, calls)
        assertNull(Link.lastResponse)
        assertEquals(View.GONE, timing.visibility)
    }
}
