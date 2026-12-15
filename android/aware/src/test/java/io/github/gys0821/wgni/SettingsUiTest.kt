package io.github.gys0821.wgni

import android.app.AlertDialog
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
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
class SettingsUiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val options = app.getSharedPreferences("choices", 0)
    private val main = shadowOf(Looper.getMainLooper())

    @After fun reset() {
        Link.listener = null
        Link.show(R.string.idle)
        if (Build.VERSION.SDK_INT >= 33) {
            app.getSystemService(LocaleManager::class.java)!!.applicationLocales = LocaleList.getEmptyLocaleList()
        }
    }

    @Test fun settingsOpensSeparatelyAndBackClosesOnlySettings() {
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = home.get()
        activity.findViewById<View>(R.id.settings).performClick()
        assertEquals(SettingsActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        home.pause().stop()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        assertTrue(screen.findViewById<TextView>(R.id.version).text.contains(BuildConfig.VERSION_NAME))
        assertEquals(R.id.language_system, screen.findViewById<RadioGroup>(R.id.languages).checkedRadioButtonId)
        screen.findViewById<View>(R.id.back).performClick()
        assertTrue(screen.isFinishing)
        settings.pause().stop().destroy()
        home.restart().start().resume()
        assertFalse(activity.isFinishing)
        home.pause().stop().destroy()
    }

    @Test @Config(sdk = [30], qualifiers = "en-rUS")
    fun legacyChoiceIsStoredAndSystemDefaultIsRestored() {
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        for ((id, label) in listOf(R.id.language_korean to "설정", R.id.language_chinese to "设置",
            R.id.language_english to "Settings", R.id.language_system to "Settings")) {
            settings.get().findViewById<View>(id).performClick()
            main.idle()
            assertEquals(AppLanguage.choices[id], AppLanguage.selected(app))
            assertEquals(label, settings.get().getString(R.string.settings))
            assertEquals(id, settings.get().findViewById<RadioGroup>(R.id.languages).checkedRadioButtonId)
        }
        settings.pause().stop().destroy()
    }

    @Test fun androidLanguageSettingsAndAppUseTheSameSelection() {
        val locales = requireNotNull(app.getSystemService(LocaleManager::class.java))
        locales.applicationLocales = LocaleList.forLanguageTags("zh-CN")
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        assertEquals(R.id.language_chinese, screen.findViewById<RadioGroup>(R.id.languages).checkedRadioButtonId)
        screen.findViewById<View>(R.id.language_korean).performClick()
        assertEquals("ko", locales.applicationLocales.toLanguageTags())
        assertEquals("설정", AppLanguage.localized(app).getString(R.string.settings))
        screen.findViewById<View>(R.id.language_english).performClick()
        assertEquals("en", locales.applicationLocales.toLanguageTags())
        screen.findViewById<View>(R.id.language_system).performClick()
        assertTrue(locales.applicationLocales.isEmpty)
        settings.pause().stop().destroy()
    }

    @Test @Config(sdk = [30])
    fun switchingLanguageWhileSharingPreservesSessionAndTimer() {
        val end = SystemClock.elapsedRealtime() + 30 * 60_000L
        Link.deadlineMs = end
        Link.changeTimer = {}
        Link.show(R.string.active, true, fixed = true)
        val since = Link.activeSince
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        home.pause().stop()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        assertFalse(settings.get().findViewById<Button>(R.id.dns_edit).isEnabled)
        settings.get().findViewById<View>(R.id.language_korean).performClick()
        main.idle()
        settings.pause().stop().destroy()
        home.restart().start().resume()
        main.idle()
        val activity = home.get()
        assertEquals("설정", activity.findViewById<Button>(R.id.settings).text.toString())
        assertEquals("허용 종료", activity.findViewById<Button>(R.id.toggle).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.selectors).visibility)
        assertTrue(activity.findViewById<TextView>(R.id.transport).text.contains("고정 코드"))
        assertEquals(since, Link.activeSince)
        assertEquals(end, Link.deadlineMs)
        assertNotNull(Link.changeTimer)
        assertNull(shadowOf(app).nextStartedService)
        home.pause().stop().destroy()
    }

    @Test @Config(qualifiers = "ko-rKR")
    fun receiverShortcutUsesTheSameDnsAsSettings() {
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        screen.findViewById<View>(R.id.dns_edit).performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        dialog.findViewById<View>(R.id.preset_cloudflare).performClick()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertEquals(DnsPreset.CLOUDFLARE, DnsSettings.load(options).preset)
        assertTrue(screen.findViewById<TextView>(R.id.dns_summary).text.contains("1.1.1.1"))
        Link.show(R.string.waiting, false)
        assertFalse(screen.findViewById<Button>(R.id.dns_edit).isEnabled)
        Link.show(R.string.idle)
        assertTrue(screen.findViewById<Button>(R.id.dns_edit).isEnabled)
        settings.pause().stop().destroy()
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = home.get()
        activity.findViewById<View>(R.id.receiver).performClick()
        assertEquals("연결", activity.findViewById<Button>(R.id.toggle).text.toString())
        assertEquals("DNS 설정", activity.findViewById<Button>(R.id.dns_edit).text.toString())
        assertTrue(activity.findViewById<TextView>(R.id.dns_summary).text.contains("1.1.1.1"))
        home.pause().stop().destroy()
    }
}
