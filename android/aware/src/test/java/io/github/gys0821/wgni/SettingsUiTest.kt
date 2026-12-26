package io.github.gys0821.wgni

import android.app.AlertDialog
import android.app.LocaleManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.LocaleList
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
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

    @Test fun bluetoothControlLinksDefaultOffAndRememberIndependentChoices() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        assertFalse(app.companionEnabled())
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        fun toggle() = settings.get().findViewById<CheckBox>(R.id.bt_app_network)
        assertEquals(View.VISIBLE, settings.get().findViewById<View>(R.id.bt_app_settings).visibility)
        assertFalse(toggle().isChecked)
        assertTrue(toggle().isEnabled)
        fun receiver() = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network)
        assertEquals(R.id.bt_receiver_off, receiver().checkedRadioButtonId)
        toggle().performClick()
        assertTrue(app.companionEnabled())
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        settings.recreate()
        assertTrue(toggle().isChecked)
        assertEquals(R.id.bt_receiver_off, receiver().checkedRadioButtonId)
        settings.get().findViewById<View>(R.id.bt_receiver_aware).performClick()
        toggle().performClick()
        assertFalse(options.getBoolean("bt_app_network", true))
        assertFalse(app.companionEnabled())
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        settings.recreate()
        assertFalse(toggle().isChecked)
        assertEquals(R.id.bt_receiver_aware, receiver().checkedRadioButtonId)
        settings.get().findViewById<View>(R.id.bt_receiver_off).performClick()
        toggle().performClick()
        assertTrue(app.companionEnabled())
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        assertNull(shadowOf(app).nextStartedService)
        settings.pause().stop().destroy()
    }

    @Test fun receiverMigratesLegacyOptOutAndKeepsAwareIndependentOfProvider() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        options.edit().putBoolean("bt_app_network", false).apply()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        fun selected() = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network).checkedRadioButtonId
        assertEquals(R.id.bt_receiver_off, selected())
        settings.get().findViewById<View>(R.id.bt_app_network).performClick()
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        assertTrue(app.companionEnabled())
        settings.get().findViewById<View>(R.id.bt_receiver_aware).performClick()
        settings.get().findViewById<View>(R.id.bt_app_network).performClick()
        settings.recreate()
        assertEquals(R.id.bt_receiver_aware, selected())
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        assertFalse(app.companionEnabled())
        settings.pause().stop().destroy()
    }

    @Test fun removedReceiverModeStaysOffUntilExplicitlyChanged() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        options.edit().putString("bt_receiver_network", "SHIZUKU").putBoolean("bt_app_network", true).apply()
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val receiver = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network)
        assertEquals(2, receiver.childCount)
        assertEquals(R.id.bt_receiver_off, receiver.checkedRadioButtonId)
        assertTrue(app.companionEnabled())
        assertNull(shadowOf(app).nextStartedService)
        receiver.findViewById<View>(R.id.bt_receiver_aware).performClick()
        settings.recreate()
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        settings.pause().stop().destroy()
    }

    @Test fun bluetoothControlLinkLocksUntilSharingOrReceivingEnds() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        options.edit().putBoolean("bt_app_network", true).apply()
        assertEquals(AppNetworkMode.AWARE, app.appNetworkMode())
        Link.show(R.string.fixed_waiting, true)
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val toggle = settings.get().findViewById<CheckBox>(R.id.bt_app_network)
        val note = settings.get().findViewById<View>(R.id.bt_app_locked)
        val group = settings.get().findViewById<RadioGroup>(R.id.bt_receiver_network)
        fun checkReceiverEnabled(enabled: Boolean) {
            for (i in 0 until group.childCount) assertEquals(enabled, group.getChildAt(i).isEnabled)
        }
        assertFalse(toggle.isEnabled)
        checkReceiverEnabled(false)
        assertEquals(View.VISIBLE, note.visibility)
        Link.show(R.string.idle)
        assertTrue(toggle.isEnabled)
        checkReceiverEnabled(true)
        assertEquals(View.GONE, note.visibility)
        toggle.performClick()
        Link.show(R.string.active, false)
        checkReceiverEnabled(false)
        assertFalse(toggle.isEnabled)
        assertFalse(toggle.isChecked)
        assertFalse(app.companionEnabled())
        settings.pause().stop().destroy()
    }

    @Test @Config(sdk = [30])
    fun unsupportedAwareLeavesOnlyOffSelected() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, false)
        options.edit().putBoolean("bt_app_network", true).apply()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        assertEquals(View.GONE, screen.findViewById<View>(R.id.bt_app_settings).visibility)
        assertFalse(app.companionEnabled())
        assertFalse(screen.findViewById<View>(R.id.bt_receiver_aware).isEnabled)
        assertTrue(screen.findViewById<View>(R.id.bt_receiver_off).isEnabled)
        assertEquals(AppNetworkMode.OFF, app.appNetworkMode())
        assertEquals(R.id.bt_receiver_off, screen.findViewById<RadioGroup>(R.id.bt_receiver_network).checkedRadioButtonId)
        assertNull(shadowOf(app).nextStartedService)
        settings.pause().stop().destroy()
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
        Link.show(R.string.active, true)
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

    @Test @Config(sdk = [35], shadows = [AwareChannelTimeoutTest.ChannelAwareShadow::class])
    fun awareChannelSettingPersistsAndLocksWhenSupported() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        val manager = requireNotNull(app.getSystemService(android.net.wifi.aware.WifiAwareManager::class.java))
        org.robolectric.shadow.api.Shadow.extract<AwareChannelTimeoutTest.ChannelAwareShadow>(manager)
            .channelSupported = true
        assertTrue(app.awareChannelSupported())
        assertEquals(AwareChannel.AUTO, app.awareChannel())
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.aware_channel_section).visibility)
        assertEquals(app.getString(R.string.aware_channel_supported),
            screen.findViewById<TextView>(R.id.aware_channel_status).text)
        val group = screen.findViewById<RadioGroup>(R.id.aware_channel_group)
        assertEquals(R.id.aware_channel_auto, group.checkedRadioButtonId)
        assertTrue(screen.findViewById<View>(R.id.aware_channel_force_5).isEnabled)
        screen.findViewById<View>(R.id.aware_channel_force_5).performClick()
        assertEquals(AwareChannel.FORCE_5GHZ, app.awareChannel())
        settings.recreate()
        assertEquals(R.id.aware_channel_force_5,
            settings.get().findViewById<RadioGroup>(R.id.aware_channel_group).checkedRadioButtonId)
        Link.show(R.string.active, false)
        assertFalse(settings.get().findViewById<View>(R.id.aware_channel_force_5).isEnabled)
        assertEquals(View.VISIBLE, settings.get().findViewById<View>(R.id.aware_channel_locked).visibility)
        Link.show(R.string.idle)
        assertTrue(settings.get().findViewById<View>(R.id.aware_channel_force_5).isEnabled)
        assertEquals(View.GONE, settings.get().findViewById<View>(R.id.aware_channel_locked).visibility)
        settings.pause().stop().destroy()
    }

    @Test @Config(sdk = [35], shadows = [AwareChannelTimeoutTest.ChannelAwareShadow::class])
    fun unsupportedAwareChannelStillAllowsExperimentalOverride() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WIFI_AWARE, true)
        options.edit().putString(AWARE_CHANNEL, AwareChannel.FORCE_5GHZ.name).apply()
        assertFalse(app.awareChannelSupported())
        assertEquals(AwareChannel.FORCE_5GHZ, app.awareChannel())
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = settings.get()
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.aware_channel_section).visibility)
        assertEquals(app.getString(R.string.aware_channel_unsupported),
            screen.findViewById<TextView>(R.id.aware_channel_status).text)
        assertEquals(R.id.aware_channel_force_5,
            screen.findViewById<RadioGroup>(R.id.aware_channel_group).checkedRadioButtonId)
        assertTrue(screen.findViewById<View>(R.id.aware_channel_prefer_5).isEnabled)
        assertTrue(screen.findViewById<View>(R.id.aware_channel_force_5).isEnabled)
        assertTrue(screen.findViewById<View>(R.id.aware_channel_prefer_24).isEnabled)
        assertTrue(screen.findViewById<View>(R.id.aware_channel_force_24).isEnabled)
        settings.pause().stop().destroy()
    }
}
