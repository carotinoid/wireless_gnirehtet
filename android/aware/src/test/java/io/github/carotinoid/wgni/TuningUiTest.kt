package io.github.carotinoid.wgni

import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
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
@Config(sdk = [35], qualifiers = "ko-rKR")
class TuningUiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val options = app.getSharedPreferences("choices", 0)
    private val main = shadowOf(Looper.getMainLooper())

    @After fun cleanup() {
        Link.listener = null
        Link.show(R.string.idle)
        options.edit().clear().apply()
    }

    @Test fun collapsibleGroupsToggleAndHelpDialogExplainsEffects() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = controller.get()
        val root = screen.findViewById<View>(R.id.root)

        assertEquals(View.GONE, screen.findViewById<View>(R.id.group_a_discovery_body).visibility)
        assertEquals(View.GONE, screen.findViewById<View>(R.id.group_b_coded_body).visibility)
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.group_a_policy_body).visibility)
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.group_b_network_body).visibility)

        screen.findViewById<View>(R.id.group_b_coded_header).performClick()
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.group_b_coded_body).visibility)

        val helpBtn = root.findViewWithTag<View>("help_b_coded_phy")
        assertNotNull(helpBtn)
        helpBtn.performClick()
        main.idle()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue(message.contains("효과"))
        assertTrue(message.contains("S=8"))
        dialog.dismiss()

        screen.findViewById<View>(R.id.group_b_coded_header).performClick()
        assertEquals(View.GONE, screen.findViewById<View>(R.id.group_b_coded_body).visibility)
        controller.pause().stop().destroy()
    }

    @Test fun editingValuesPersistsAndResetsByRole() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        var screen = controller.get()
        var root = screen.findViewById<View>(R.id.root)

        // Toggle A policy setting
        val allowPeer = root.findViewWithTag<CheckBox>("a_allow_peer_tuning")
        assertTrue(allowPeer.isChecked)
        allowPeer.performClick()
        assertFalse(ProviderTuning.load(options).allowPeerTuning)

        // Expand MTU group and edit VPN MTU
        screen.findViewById<View>(R.id.group_b_mtu_header).performClick()
        root.findViewWithTag<View>("b_vpn_mtu").performClick()
        main.idle()
        val mtuDialog = ShadowAlertDialog.getLatestAlertDialog()
        val input = mtuDialog.findViewById<EditText>(android.R.id.edit)
            ?: findEditText(mtuDialog.window!!.decorView)
        assertNotNull(input)
        input!!.setText("1280")
        mtuDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertEquals(1280, ReceiverTuning.load(options).vpnMtu)

        // Expand Coded group and pick S=2
        screen.findViewById<View>(R.id.group_b_coded_header).performClick()
        root.findViewWithTag<View>("b_coded_phy").performClick()
        main.idle()
        val phyDialog = ShadowAlertDialog.getLatestAlertDialog()
        phyDialog.listView.performItemClick(null, 1, 1)
        main.idle()
        assertEquals(2, SyncTuning.load(options).codedPhy)

        controller.recreate()
        screen = controller.get()
        root = screen.findViewById<View>(R.id.root)
        assertFalse(root.findViewWithTag<CheckBox>("a_allow_peer_tuning").isChecked)
        assertEquals(1280, ReceiverTuning.load(options).vpnMtu)
        assertEquals(2, SyncTuning.load(options).codedPhy)

        // Reset B only
        screen.findViewById<Button>(R.id.b_reset_defaults).performClick()
        main.idle()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertEquals(1500, ReceiverTuning.load(options).vpnMtu)
        assertEquals(8, SyncTuning.load(options).codedPhy)
        assertFalse(ProviderTuning.load(options).allowPeerTuning)

        // Reset A
        screen.findViewById<Button>(R.id.a_reset_defaults).performClick()
        main.idle()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertTrue(ProviderTuning.load(options).allowPeerTuning)
        controller.pause().stop().destroy()
    }

    @Test fun activeSessionLocksTuningControlsButAllowsExpandAndHelp() {
        Link.show(R.string.active, false)
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = controller.get()
        val root = screen.findViewById<View>(R.id.root)

        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.bt_app_locked).visibility)
        assertFalse(root.findViewWithTag<View>("a_allow_peer_tuning").isEnabled)
        assertFalse(screen.findViewById<View>(R.id.a_reset_defaults).isEnabled)
        assertFalse(screen.findViewById<View>(R.id.b_reset_defaults).isEnabled)

        // Expand and inspect help while connected
        screen.findViewById<View>(R.id.group_b_coded_header).performClick()
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.group_b_coded_body).visibility)
        assertFalse(root.findViewWithTag<View>("b_coded_phy").isEnabled)
        assertTrue(root.findViewWithTag<View>("help_b_coded_phy").isEnabled)
        assertFalse(root.findViewWithTag<View>("preset_coded").isEnabled)
        assertTrue(root.findViewWithTag<View>("help_preset_coded").isEnabled)
        root.findViewWithTag<View>("help_b_coded_phy").performClick()
        main.idle()
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
        controller.pause().stop().destroy()
    }

    @Test fun presetsDialogPreviewsCharacteristicsAppliesAndTracksCustomEdits() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        var screen = controller.get()
        var root = screen.findViewById<View>(R.id.root)

        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.group_b_presets_body).visibility)
        val codedPresetBtn = root.findViewWithTag<Button>("preset_coded")
        assertTrue(codedPresetBtn.text.contains("표준 S=8"))

        // Open Coded PHY preset picker and select Extreme Range
        codedPresetBtn.performClick()
        main.idle()
        val codedDialog = ShadowAlertDialog.getLatestAlertDialog()
        val detail = codedDialog.window!!.decorView.findViewWithTag<TextView>("preset_detail")
        assertNotNull(detail)
        assertTrue(detail.text.contains("768–1500 B"))
        codedDialog.window!!.decorView.findViewWithTag<View>("preset_option_coded_extreme_range").performClick()
        main.idle()
        assertTrue(detail.text.contains("768/512 B"))
        codedDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()

        val afterCoded = SyncTuning.load(options)
        assertEquals(8, afterCoded.codedPhy)
        assertEquals(768, afterCoded.codedTcpMaxBytes)
        assertEquals(512, afterCoded.codedTcpMinBytes)
        assertEquals(12, afterCoded.codedQueueMaxKb)
        assertEquals(9, afterCoded.codedAckGroupMax)
        assertTrue(codedPresetBtn.text.contains("초장거리 한계"))

        // Apply Classic High Throughput preset without disturbing Coded preset
        root.findViewWithTag<Button>("preset_classic").performClick()
        main.idle()
        val classicDialog = ShadowAlertDialog.getLatestAlertDialog()
        classicDialog.window!!.decorView.findViewWithTag<View>("preset_option_classic_high_throughput").performClick()
        classicDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()

        val afterClassic = SyncTuning.load(options)
        assertEquals(12288, afterClassic.classicBatchBytes)
        assertEquals(0, afterClassic.classicCoalesceTenthsMs)
        assertEquals(9, afterClassic.classicAckGroupMax)
        assertEquals(512, afterClassic.codedTcpMinBytes)

        // Recreate preserves preset display; manual edit flips Classic to Custom
        controller.recreate()
        screen = controller.get()
        root = screen.findViewById<View>(R.id.root)
        assertTrue(root.findViewWithTag<Button>("preset_coded").text.contains("초장거리 한계"))
        assertTrue(root.findViewWithTag<Button>("preset_classic").text.contains("고속 전송"))

        SyncTuning.load(options).copy(classicBatchBytes = 6144).save(options)
        controller.recreate()
        screen = controller.get()
        root = screen.findViewById<View>(R.id.root)
        assertTrue(root.findViewWithTag<Button>("preset_classic").text.contains("사용자 지정"))
        assertTrue(root.findViewWithTag<Button>("preset_coded").text.contains("초장거리 한계"))

        // Help button works for presets
        root.findViewWithTag<View>("help_preset_aware").performClick()
        main.idle()
        val helpDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(helpDialog.isShowing)
        assertTrue(helpDialog.findViewById<TextView>(android.R.id.message).text.contains("TCP_NODELAY"))
        helpDialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun blockQuicAndPerAppVpnControlsPersistLockAndReset() {
        val pm = shadowOf(app.packageManager)
        fun installLauncherApp(pkg: String, label: String) {
            val info = android.content.pm.PackageInfo().apply {
                packageName = pkg
                applicationInfo = android.content.pm.ApplicationInfo().apply {
                    packageName = pkg
                    nonLocalizedLabel = label
                }
            }
            val act = android.content.pm.ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.MainActivity"
                applicationInfo = info.applicationInfo
                nonLocalizedLabel = label
            }
            pm.installPackage(info)
            pm.addOrUpdateActivity(act)
            val filter = android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            }
            pm.addIntentFilterForActivity(android.content.ComponentName(pkg, act.name), filter)
        }
        installLauncherApp("com.example.browser", "Sample Browser")
        installLauncherApp("com.example.chat", "Sample Chat")

        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        var screen = controller.get()
        var root = screen.findViewById<View>(R.id.root)

        val quic = root.findViewWithTag<CheckBox>("b_block_quic")
        assertFalse(quic.isChecked)
        quic.performClick()
        assertTrue(ReceiverTuning.load(options).blockQuic)

        val appsBtn = root.findViewWithTag<Button>("b_vpn_apps")
        assertTrue(appsBtn.text.contains("모든 앱"))
        appsBtn.performClick()
        main.idle()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val decor = dialog.window!!.decorView
        val search = decor.findViewWithTag<EditText>("vpn_apps_search")
        val browserBox = decor.findViewWithTag<CheckBox>("vpn_app_com.example.browser")
        val chatBox = decor.findViewWithTag<CheckBox>("vpn_app_com.example.chat")
        assertNotNull(search)
        assertNotNull(browserBox)
        assertNotNull(chatBox)

        search.setText("browser")
        main.idle()
        assertEquals(View.VISIBLE, browserBox.visibility)
        assertEquals(View.GONE, chatBox.visibility)
        browserBox.performClick()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertEquals(setOf("com.example.browser"), ReceiverTuning.load(options).vpnAllowedApps)
        assertTrue(appsBtn.text.contains("1개"))

        controller.recreate()
        screen = controller.get()
        root = screen.findViewById<View>(R.id.root)
        assertTrue(root.findViewWithTag<CheckBox>("b_block_quic").isChecked)
        assertTrue(root.findViewWithTag<Button>("b_vpn_apps").text.contains("1개"))

        // Active session locks both controls.
        Link.show(R.string.active, false)
        assertFalse(root.findViewWithTag<View>("b_block_quic").isEnabled)
        assertFalse(root.findViewWithTag<View>("b_vpn_apps").isEnabled)
        Link.show(R.string.idle)
        assertTrue(root.findViewWithTag<View>("b_block_quic").isEnabled)
        assertTrue(root.findViewWithTag<View>("b_vpn_apps").isEnabled)

        // Neutral button clears back to all apps.
        root.findViewWithTag<Button>("b_vpn_apps").performClick()
        main.idle()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        main.idle()
        assertTrue(ReceiverTuning.load(options).vpnAllowedApps.isEmpty())
        assertTrue(root.findViewWithTag<Button>("b_vpn_apps").text.contains("모든 앱"))

        // Re-select and verify B reset clears both fields.
        ReceiverTuning(blockQuic = true, vpnAllowedApps = setOf("com.example.chat")).save(options)
        screen.findViewById<Button>(R.id.b_reset_defaults).performClick()
        main.idle()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertFalse(ReceiverTuning.load(options).blockQuic)
        assertTrue(ReceiverTuning.load(options).vpnAllowedApps.isEmpty())
        controller.pause().stop().destroy()
    }

    @Test fun tuningDialogsRejectNonFiniteTenthsAndRespectDynamicBounds() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val screen = controller.get()
        val root = screen.findViewById<View>(R.id.root)

        val coalesce = root.findViewWithTag<View>("b_classic_coalesce")
        for (invalid in listOf("NaN", "Infinity", "-0.1")) {
            coalesce.performClick()
            main.idle()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val input = findEditText(dialog.window!!.decorView)!!
            input.setText(invalid)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertEquals(SyncTuning.DEFAULT.classicCoalesceTenthsMs, SyncTuning.load(options).classicCoalesceTenthsMs)
            dialog.dismiss()
        }

        // Lower codedTcpMaxBytes to 1024 and verify b_coded_tcp_min rejects 1100.
        SyncTuning(codedTcpMaxBytes = 1024, codedTcpMinBytes = 768).save(options)
        controller.recreate()
        val reloaded = controller.get().findViewById<View>(R.id.root)
        reloaded.findViewWithTag<View>("b_coded_tcp_min").performClick()
        main.idle()
        val minDialog = ShadowAlertDialog.getLatestAlertDialog()
        val minInput = findEditText(minDialog.window!!.decorView)!!
        minInput.setText("1100")
        minDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        main.idle()
        assertEquals(768, SyncTuning.load(options).codedTcpMinBytes)
        minDialog.dismiss()
        controller.pause().stop().destroy()
    }

    private fun findEditText(view: View): EditText? {
        if (view is EditText) return view
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findEditText(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
}
