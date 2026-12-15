package io.github.gys0821.wgni

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionLogTest {
    private val app = RuntimeEnvironment.getApplication()
    private val history = ConnectionLog(app)
    private val main = shadowOf(Looper.getMainLooper())

    @After fun reset() {
        Link.inspect = null
        Link.reportProbe = null
        Link.listener = null
        Link.show(R.string.idle)
    }

    @Test fun rowsSurviveReopeningAndWrapInInsertionOrder() {
        repeat(107) { history.record(false, true, LogEvent.RECONNECTING, value = it + 1L) }
        val reopened = ConnectionLog(app)
        assertEquals((107L downTo 8L).toList(), reopened.entries().map { it.value })
        reopened.clear()
        assertTrue(history.entries().isEmpty())
        history.record(true, false, LogEvent.CONNECTED)
        assertEquals(LogEvent.CONNECTED, reopened.entries().single().event)
    }

    @Test fun malformedOrUnknownRowsDoNotBreakTheLog() {
        repeat(3) { history.record(true, true, LogEvent.STANDBY) }
        val prefs = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
        prefs.edit().putString("2", "bad JSON")
            .putString("3", prefs.getString("3", "")!!.replace("STANDBY", "UNRECOGNIZED")).apply()
        assertEquals(1L, history.entries().single().id)
        history.record(true, true, LogEvent.STOPPED)
        assertEquals(listOf(4L, 1L), history.entries().map { it.id })
    }

    @Test fun mainOpensLogAndNavigationCreatesNoEvents() {
        val mainScreen = Robolectric.buildActivity(MainActivity::class.java).setup()
        val home = mainScreen.get()
        for (id in listOf(R.id.receiver, R.id.fixed, R.id.provider, R.id.open_log)) {
            home.findViewById<View>(id).performClick()
        }
        assertEquals(ConnectionLogActivity::class.java.name, shadowOf(home).nextStartedActivity.component?.className)
        assertTrue(history.entries().isEmpty())
        mainScreen.pause().stop().destroy()
    }

    @Test @Config(sdk = [30, 35])
    fun liveUpdatesAndConfirmedClearLeaveSharingAndSettingsAlone() {
        val choices = app.getSharedPreferences("choices", Context.MODE_PRIVATE)
        choices.edit().putBoolean("fixed", true).apply()
        val deadline = SystemClock.elapsedRealtime() + 60000
        Link.deadlineMs = deadline
        Link.changeTimer = { fail("The log must not change the timer") }
        Link.show(R.string.active, true, fixed = true)
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val screen = controller.get()
        val list = screen.findViewById<ListView>(R.id.log_entries)
        val clear = screen.findViewById<Button>(R.id.clear_log)
        assertFalse(clear.isEnabled)
        assertEquals(View.VISIBLE, list.emptyView.visibility)
        history.record(true, true, LogEvent.CONNECTED)
        history.record(true, true, LogEvent.RETURN, fault = Fault.HEARTBEAT, value = 1)
        main.idle()
        assertEquals(2, list.count)
        val first = list.adapter.getView(0, null, list)
        assertEquals("HEARTBEAT", first.findViewById<TextView>(R.id.log_fault).text)
        assertTrue(first.findViewById<TextView>(R.id.log_time).text.matches(Regex("[0-9]{2}:[0-9]{2}:[0-9]{2}")))
        val recycled = list.adapter.getView(1, first, list)
        assertEquals(View.GONE, recycled.findViewById<View>(R.id.log_fault).visibility)
        assertEquals(View.GONE, recycled.findViewById<View>(R.id.log_reason).visibility)
        for (choice in listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
            assertTrue(clear.isEnabled)
            clear.performClick()
            ShadowAlertDialog.getLatestAlertDialog().getButton(choice).performClick()
            main.idle()
            assertEquals(if (choice == AlertDialog.BUTTON_NEGATIVE) 2 else 0, list.count)
        }
        assertEquals(View.VISIBLE, list.emptyView.visibility)
        assertFalse(clear.isEnabled)
        assertTrue(choices.getBoolean("fixed", false))
        assertEquals(true, Link.provider)
        assertEquals(deadline, Link.deadlineMs)
        assertNotNull(Link.changeTimer)
        assertNull(shadowOf(app).nextStartedService)
        controller.pause().stop()
        history.record(true, true, LogEvent.EXPIRED)
        main.idle()
        assertEquals(0, list.count)
        controller.restart().start().resume()
        assertEquals(1, list.count)
        screen.findViewById<View>(R.id.back).performClick()
        assertTrue(screen.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [30])
    fun storedEventsAndReasonsFollowLanguage() {
        history.record(true, false, LogEvent.FAILED, R.string.mobile)
        for (tag in listOf("en", "zh-CN", "ko")) {
            app.getSharedPreferences("choices", Context.MODE_PRIVATE).edit().putString(AppLanguage.KEY, tag).apply()
            val localized = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
            val list = controller.get().findViewById<ListView>(R.id.log_entries)
            val row = list.adapter.getView(0, null, list)
            assertEquals(localized.getString(R.string.log_failed), row.findViewById<TextView>(R.id.log_event).text)
            assertEquals(localized.getString(R.string.mobile), row.findViewById<TextView>(R.id.log_reason).text)
            assertTrue(row.findViewById<TextView>(R.id.log_context).text.contains(localized.getString(R.string.once)))
            controller.pause().stop().destroy()
        }
    }

    @Test fun interruptionIsNotInferredFromAVisibleSessionOrReportedTwice() {
        val first = history.begin(true, true)
        Link.inspect = { Snapshot() }
        history.record(true, true, LogEvent.STANDBY, session = first)
        history.recoverInterrupted()
        assertEquals(LogEvent.STANDBY, history.entries().first().event)
        history.clear()
        history.record(true, true, LogEvent.CONNECTED, session = first)
        Link.inspect = null
        val reopened = ConnectionLog(app)
        reopened.recoverInterrupted()
        reopened.recoverInterrupted()
        val interruption = reopened.entries().single { it.event == LogEvent.UNFINISHED }
        assertEquals(first, interruption.session)
        val second = reopened.begin(false, true)
        assertNotEquals(first, second)
        reopened.record(false, true, LogEvent.STOPPED, session = second)
        reopened.recoverInterrupted()
        assertEquals(LogEvent.STOPPED, reopened.entries().first().event)
    }

    @Test fun oldRowsRemainReadableAndInvalidEvidenceIsIgnored() {
        history.record(false, true, LogEvent.LOST, fault = Fault.PEER_READ)
        val prefs = app.getSharedPreferences("connection_log", Context.MODE_PRIVATE)
        val row = org.json.JSONObject(prefs.getString("1", "")!!)
        row.put("snapshot", org.json.JSONObject().put("stage", "private.example"))
        prefs.edit().putString("1", row.toString()).apply()
        val entry = history.entries().single()
        assertEquals(Fault.PEER_READ, entry.fault)
        assertNull(entry.snapshot)
        assertFalse(LogText(app).export(listOf(entry)).contains("private.example"))
    }

    @Test @Config(sdk = [30, 35])
    fun eventAndRecentIssueOpenSameSnapshotAndExportUsesDocumentPicker() {
        val session = history.begin(false, true)
        val details = Snapshot(stage = Stage.ACTIVE, channels = listOf(5180), elapsedMs = 22000,
            traffic = TrafficSample(sent = 3800, received = 400, dropped = 7, pings = 2, pongs = 1),
            dns = DnsSample(0, 1, 2, 16, 5))
        history.record(false, true, LogEvent.VPN_DROP, session = session, snapshot = details)
        history.record(false, true, LogEvent.STOPPED, session = session)
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val screen = controller.get()
        val list = screen.findViewById<ListView>(R.id.log_entries)
        assertTrue(list.adapter.isEnabled(1))
        list.performItemClick(list.adapter.getView(1, null, list), 1, 2)
        val first = ShadowAlertDialog.getLatestAlertDialog()
        val content = shadowOf(first).message.toString()
        assertTrue(content.contains("5180 MHz"))
        assertTrue(content.contains("RCODE 5"))
        assertTrue(content.contains(screen.getString(R.string.hint_drop)))
        first.dismiss()
        screen.findViewById<View>(R.id.diagnostics_tab).performClick()
        assertEquals(View.GONE, screen.findViewById<View>(R.id.log_history).visibility)
        assertEquals(View.GONE, screen.findViewById<View>(R.id.check_internet).visibility)
        assertEquals(screen.getString(R.string.log_drop), screen.findViewById<TextView>(R.id.issue_title).text)
        screen.findViewById<View>(R.id.show_issue).performClick()
        val recent = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(content, shadowOf(recent).message.toString())
        recent.dismiss()
        screen.findViewById<View>(R.id.export_log).performClick()
        val intent = shadowOf(screen).nextStartedActivity
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("text/plain", intent.type)
        assertFalse(intent.hasExtra(Intent.EXTRA_TEXT))
        val uri = Uri.parse("content://test/wgni.txt")
        val closed = CountDownLatch(1)
        val output = object : ByteArrayOutputStream() {
            override fun close() = closed.countDown()
        }
        shadowOf(app.contentResolver).registerOutputStreamSupplier(uri) { output }
        shadowOf(screen).receiveResult(intent, Activity.RESULT_OK, Intent().setData(uri))
        assertTrue(closed.await(3, TimeUnit.SECONDS))
        assertTrue(output.toString("UTF-8").contains(content))
        assertEquals(LogText(app).export(history.entries()), output.toString("UTF-8"))
        main.idle()
        controller.pause().stop().destroy()
    }

    @Test fun diagnosticsShowCurrentProbeAndCancelOnReconnect() {
        Link.show(R.string.active, false)
        Link.inspect = { Snapshot(stage = Stage.ACTIVE) }
        Link.reportProbe = { _, _ -> fail("Unexpected network check") }
        val controller = Robolectric.buildActivity(ConnectionLogActivity::class.java).setup()
        val screen = controller.get()
        screen.findViewById<View>(R.id.diagnostics_tab).performClick()
        val action = screen.findViewById<Button>(R.id.check_internet)
        assertEquals(View.VISIBLE, action.visibility)
        history.record(false, true, LogEvent.PROBE_OK, snapshot = Snapshot(probe = ProbeResult.OK, probeMs = 270))
        main.idle()
        val result = screen.findViewById<TextView>(R.id.probe_result)
        assertTrue(result.text.contains("270"))
        action.performClick()
        val confirmation = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(confirmation.isShowing)
        Link.reportProbe = null
        Link.show(R.string.recovering, false)
        history.record(false, true, LogEvent.RETRY, value = 2)
        main.idle()
        assertFalse(confirmation.isShowing)
        assertEquals(View.GONE, action.visibility)
        history.record(false, true, LogEvent.RECOVERED)
        main.idle()
        assertEquals(View.GONE, result.visibility)
        controller.pause().stop().destroy()
    }
}
