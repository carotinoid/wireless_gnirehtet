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
        root.findViewWithTag<View>("help_b_coded_phy").performClick()
        main.idle()
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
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
