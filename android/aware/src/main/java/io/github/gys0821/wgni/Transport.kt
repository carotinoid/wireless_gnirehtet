package io.github.gys0821.wgni

import android.Manifest.permission.*
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.aware.WifiAwareManager
import android.os.Build

internal enum class Transport(val label: Int, val intro: Int) {
    AWARE(R.string.transport_name, R.string.aware_intro),
    CLASSIC(R.string.transport_classic, R.string.classic_intro),
    CODED(R.string.transport_coded, R.string.coded_intro);

    val permissionError get() = if (this == AWARE) R.string.permission else R.string.bt_permission

    fun permissions(host: Boolean): List<String> = when {
        this == AWARE -> listOf(if (Build.VERSION.SDK_INT >= 33) NEARBY_WIFI_DEVICES else ACCESS_FINE_LOCATION)
        Build.VERSION.SDK_INT < 31 -> if (this == CODED && !host) listOf(ACCESS_FINE_LOCATION) else emptyList()
        this == CLASSIC -> listOf(BLUETOOTH_CONNECT)
        host -> listOf(BLUETOOTH_CONNECT, BLUETOOTH_ADVERTISE)
        else -> listOf(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
    }
}

internal fun Context.hasTransportPermissions(transport: Transport, host: Boolean) =
    transport.permissions(host).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

internal fun Context.awareError(): Int? = when {
    !packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) -> R.string.unsupported
    getSystemService(WifiAwareManager::class.java)?.isAvailable != true -> R.string.unavailable
    else -> null
}

internal fun Context.transportError(transport: Transport, host: Boolean): Int? {
    if (transport == Transport.AWARE) return awareError()
    val coded = transport == Transport.CODED
    val feature = if (coded) PackageManager.FEATURE_BLUETOOTH_LE else PackageManager.FEATURE_BLUETOOTH
    val unsupported = if (coded) R.string.coded_unsupported else R.string.bt_unsupported
    if (!packageManager.hasSystemFeature(feature)) return unsupported
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return unsupported
    return when {
        !adapter.isEnabled -> R.string.bt_disabled
        coded && (!adapter.isLeCodedPhySupported || !adapter.isLeExtendedAdvertisingSupported) -> unsupported
        coded && !host && Build.VERSION.SDK_INT < 31 &&
            getSystemService(LocationManager::class.java)?.isLocationEnabled != true -> R.string.bt_permission
        else -> null
    }
}
