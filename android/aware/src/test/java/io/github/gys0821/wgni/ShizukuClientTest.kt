package io.github.gys0821.wgni

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers.getField
import rikka.shizuku.Shizuku

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuClientTest {
    private val main = shadowOf(Looper.getMainLooper())
    private val failures = mutableListOf<ShizukuClient.Status>()
    private val client = ShizukuClient(RuntimeEnvironment.getApplication(),
        ready = { _, _ -> fail("Unexpected network") },
        failed = { failures.add(it) })

    private fun expectFailure(state: ShizukuClient.Status) {
        assertEquals(state, ShizukuClient.status())
        client.start()
        client.start()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (failures.isEmpty() && System.nanoTime() < until) {
            main.idle()
            Thread.sleep(10)
        }
        client.close()
        main.idle()
        assertEquals(listOf(state), failures)
    }

    @Test @Config(sdk = [30, 35])
    fun missingHostDoesNotLaunchAPromptOrRetry() {
        assertFalse(ShizukuClient.requestPermission(11))
        expectFailure(ShizukuClient.Status.MISSING)
    }

    @Test fun cancellationDiscardsQueuedFailure() {
        client.start()
        client.close()
        val worker = getField<ExecutorService>(client, "worker")
        assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS))
        main.idle()
        assertTrue(failures.isEmpty())
    }

    @Implements(value = Shizuku::class, isInAndroidSdk = false)
    class DeniedHost {
        companion object {
            var prompt: Int? = null
            @Implementation @JvmStatic fun pingBinder() = true
            @Implementation @JvmStatic fun isPreV11() = false
            @Implementation @JvmStatic fun getVersion() = 13
            @Implementation @JvmStatic fun checkSelfPermission() = PackageManager.PERMISSION_DENIED
            @Implementation @JvmStatic fun requestPermission(code: Int) { prompt = code }
        }
    }

    @Test @Config(shadows = [DeniedHost::class], instrumentedPackages = ["rikka.shizuku"])
    fun onlyTheExplicitSettingsActionMayAskForAccess() {
        expectFailure(ShizukuClient.Status.DENIED)
        assertNull(DeniedHost.prompt)
        assertTrue(ShizukuClient.requestPermission(12))
        assertEquals(12, DeniedHost.prompt)
    }

    @Implements(value = Shizuku::class, isInAndroidSdk = false)
    class DyingHost {
        companion object {
            lateinit var connection: ServiceConnection
            val removal = mutableListOf<Boolean>()
            val name = ComponentName("io.github.gys0821.wgni", "TestLinkService")
            @Implementation @JvmStatic fun pingBinder() = true
            @Implementation @JvmStatic fun isPreV11() = false
            @Implementation @JvmStatic fun getVersion() = 13
            @Implementation @JvmStatic fun checkSelfPermission() = PackageManager.PERMISSION_GRANTED
            @Suppress("UNUSED_PARAMETER")
            @Implementation @JvmStatic fun bindUserService(args: Shizuku.UserServiceArgs, conn: ServiceConnection) {
                connection = conn
                conn.onServiceConnected(name, object : ITestLink.Stub() {
                    override fun open(owner: IBinder): Bundle = throw RemoteException()
                    override fun activate(owner: IBinder) = error("Cannot activate")
                    override fun close(owner: IBinder) = Unit
                    override fun destroy() = Unit
                })
            }
            @Suppress("UNUSED_PARAMETER")
            @Implementation @JvmStatic fun unbindUserService(
                args: Shizuku.UserServiceArgs, conn: ServiceConnection, remove: Boolean
            ) {
                assertSame(connection, conn)
                removal.add(remove)
            }
        }
    }

    @Test @Config(shadows = [DyingHost::class], instrumentedPackages = ["rikka.shizuku"])
    fun failedOpenReleasesBothHostAndLocalCacheEvenWithoutDeathNotification() {
        assertEquals(ShizukuClient.Status.READY, ShizukuClient.status())
        client.start()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (failures.isEmpty() && System.nanoTime() < until) {
            main.idle()
            Thread.sleep(10)
        }
        assertEquals(listOf(ShizukuClient.Status.FAILED), failures)
        assertTrue(getField<ExecutorService>(client, "worker").awaitTermination(3, TimeUnit.SECONDS))
        main.idle()
        assertEquals(listOf(true, false), DyingHost.removal)
        DyingHost.connection.onServiceDisconnected(DyingHost.name)
        DyingHost.connection.onServiceConnected(DyingHost.name, null)
        assertEquals(1, failures.size)
    }
}
