package io.github.gys0821.wgni

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkAddress
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.net.InetAddress
import kotlin.system.exitProcess

// Created by Shizuku in a dedicated UserService process, never exported by
// Android. Only the requesting app may create the single fixed local link.
// There is no command execution, caller-selected address or interface, global
// routing change, settings write, or operation on another app's network.
class TestLinkService(private val context: Context) : ITestLink.Stub() {
    private val appUid = context.applicationInfo.uid
    private var owner: IBinder? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var iface: String? = null
    private var published = false
    private var destroyed = false
    private val death = IBinder.DeathRecipient { synchronized(this) { release() } }

    // System SDK only. Keep all version-dependent calls inside the explicitly
    // authorized UserService. These overloads exist on AOSP 11 through 16.
    private val manager: Any by lazy {
        @Suppress("WrongConstant")
        context.getSystemService("test_network") ?: run {
            val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
            requireNotNull(cm.javaClass.getMethod("startOrGetTestNetworkManager").invoke(cm))
        }
    }

    private fun <T> asService(block: () -> T): T {
        if (Binder.getCallingUid() != appUid) throw SecurityException("Wrong client")
        check(!destroyed)
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    @Synchronized override fun open(owner: IBinder): Bundle = asService {
        check(this.owner == null)
        try {
            owner.linkToDeath(death, 0)
            this.owner = owner
            val local = LinkAddress::class.java
                .getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
                .newInstance(InetAddresses.parseNumericAddress("192.0.2.1"), 30)
            val tun = requireNotNull(manager.javaClass
                .getMethod("createTunInterface", Array<LinkAddress>::class.java)
                .invoke(manager, arrayOf(local) as Any))
            val fd = tun.javaClass.getMethod("getFileDescriptor").invoke(tun) as ParcelFileDescriptor
            descriptor = fd
            val name = tun.javaClass.getMethod("getInterfaceName").invoke(tun) as String
            check(name.matches(Regex("testtun[0-9]+")))
            iface = name
            Bundle().apply {
                putString("iface", name)
                putParcelable("tun", fd)
            }
        } catch (_: Exception) {
            release()
            throw IllegalStateException("Test network unavailable")
        }
    }

    @Synchronized override fun activate(owner: IBinder): Boolean = asService {
        check(owner == this.owner && !published)
        try {
            // The network is metered and has no INTERNET capability. Android
            // removes the agent when the app's request is released or its
            // owner binder dies. Keep the test interface open for the probe.
            manager.javaClass.getMethod("setupTestNetwork", String::class.java, IBinder::class.java)
                .invoke(manager, requireNotNull(iface), owner)
            published = true
            true
        } catch (_: Exception) {
            release()
            false
        }
    }

    @Synchronized override fun close(owner: IBinder) = asService {
        if (this.owner == owner) release()
    }

    private fun release() {
        runCatching { owner?.unlinkToDeath(death, 0) }
        runCatching { descriptor?.close() }
        owner = null
        descriptor = null
        iface = null
        published = false
    }

    @Synchronized override fun destroy() {
        val caller = Binder.getCallingUid()
        if (caller != Process.myUid() && caller != appUid) throw SecurityException("Wrong caller")
        destroyed = true
        release()
        // Only the dedicated Shizuku process may terminate itself.
        if (Process.myUid() != appUid) exitProcess(0)
    }
}
