package com.jeremy.ai.agent

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

data class ConnectivityActionResult(
    val feature: String,
    val requested: String,
    val verified: Boolean,
    val actualState: String,
    val methodUsed: String,
    val fallbackOpened: Boolean = false
)

object ConnectivityController {

    fun hasWriteSecureSettings(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getStatusSummary(context: Context): String {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        val wifiEnabled = wifiManager?.isWifiEnabled == true
        val wifiScanAlways = runCatching {
            Settings.Global.getInt(context.contentResolver, "wifi_scan_always_enabled", 0) == 1
        }.getOrDefault(false)

        val btEnabled = btManager?.adapter?.isEnabled == true

        val activeNetwork = cm?.activeNetwork
        val caps = cm?.getNetworkCapabilities(activeNetwork)
        val transport = when {
            caps == null -> "None"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN/Mesh"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }

        return buildString {
            appendLine("Active Transport: $transport")
            appendLine("Wi-Fi Radio: ${if (wifiEnabled) "ON" else "OFF"}")
            appendLine("Wi-Fi Background Scan Always: ${if (wifiScanAlways) "ON" else "OFF"}")
            appendLine("Bluetooth Radio: ${if (btEnabled) "ON" else "OFF"}")
            append("WRITE_SECURE_SETTINGS: ${if (hasWriteSecureSettings(context)) "GRANTED" else "MISSING"}")
        }
    }

    /**
     * Toggles Wi-Fi background scanning directly via WRITE_SECURE_SETTINGS.
     */
    fun setWifiScanAlwaysEnabled(context: Context, enabled: Boolean): ConnectivityActionResult {
        val targetInt = if (enabled) 1 else 0
        var method = "Settings.Global"

        val wroteDirect = runCatching {
            Settings.Global.putInt(context.contentResolver, "wifi_scan_always_enabled", targetInt)
        }.getOrDefault(false)

        if (!wroteDirect && ShizukuBridge.isReady()) {
            method = "Shizuku settings put global"
            ShizukuBridge.runShellCommand("settings put global wifi_scan_always_enabled $targetInt")
        }

        val actualInt = runCatching {
            Settings.Global.getInt(context.contentResolver, "wifi_scan_always_enabled", -1)
        }.getOrDefault(-1)

        return ConnectivityActionResult(
            feature = "wifi_scan_always_enabled",
            requested = if (enabled) "ON" else "OFF",
            verified = actualInt == targetInt,
            actualState = when (actualInt) {
                1 -> "ON"
                0 -> "OFF"
                else -> "UNKNOWN"
            },
            methodUsed = method
        )
    }

    /**
     * Enables or disables Wi-Fi using:
     * 1. Legacy WifiManager API (pre-Q / privileged)
     * 2. Shizuku `cmd wifi set-wifi-enabled`
     * 3. WRITE_SECURE_SETTINGS `Settings.Global.WIFI_ON`
     * 4. Internet Settings Panel fallback
     */
    suspend fun setWifiEnabled(
        context: Context,
        enabled: Boolean,
        openPanelOnFallback: Boolean = true
    ): ConnectivityActionResult {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return ConnectivityActionResult("wifi", enabled.toString(), false, "UNAVAILABLE", "None")

        if (wifiManager.isWifiEnabled == enabled) {
            return ConnectivityActionResult(
                feature = "wifi",
                requested = if (enabled) "ON" else "OFF",
                verified = true,
                actualState = if (enabled) "ON" else "OFF",
                methodUsed = "Already in requested state"
            )
        }

        var method = "WifiManager"
        @Suppress("DEPRECATION")
        val legacyAccepted = runCatching { wifiManager.setWifiEnabled(enabled) }.getOrDefault(false)

        if (!legacyAccepted && ShizukuBridge.isReady()) {
            method = "Shizuku cmd wifi"
            val arg = if (enabled) "enabled" else "disabled"
            ShizukuBridge.runShellCommand("cmd wifi set-wifi-enabled $arg")
        }

        if (hasWriteSecureSettings(context)) {
            runCatching {
                Settings.Global.putInt(context.contentResolver, Settings.Global.WIFI_ON, if (enabled) 1 else 0)
            }
            if (method == "WifiManager" && !legacyAccepted) {
                method = "Settings.Global.WIFI_ON"
            }
        }

        // Wait briefly for radio state transition and verify
        delay(900)
        val actual = wifiManager.isWifiEnabled
        if (actual == enabled) {
            return ConnectivityActionResult(
                feature = "wifi",
                requested = if (enabled) "ON" else "OFF",
                verified = true,
                actualState = if (actual) "ON" else "OFF",
                methodUsed = method
            )
        }

        var fallbackOpened = false
        if (openPanelOnFallback) {
            fallbackOpened = openInternetPanel(context)
        }

        return ConnectivityActionResult(
            feature = "wifi",
            requested = if (enabled) "ON" else "OFF",
            verified = false,
            actualState = if (actual) "ON" else "OFF",
            methodUsed = method,
            fallbackOpened = fallbackOpened
        )
    }

    /**
     * Enables or disables Bluetooth using:
     * 1. Shizuku `cmd bluetooth_manager enable/disable`
     * 2. BluetoothAdapter.enable()/disable() (when permitted)
     * 3. WRITE_SECURE_SETTINGS `Settings.Global.BLUETOOTH_ON`
     * 4. Bluetooth Settings screen fallback
     */
    suspend fun setBluetoothEnabled(
        context: Context,
        enabled: Boolean,
        openSettingsOnFallback: Boolean = true
    ): ConnectivityActionResult {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
            ?: return ConnectivityActionResult("bluetooth", enabled.toString(), false, "UNAVAILABLE", "None")

        if (adapter.isEnabled == enabled) {
            return ConnectivityActionResult(
                feature = "bluetooth",
                requested = if (enabled) "ON" else "OFF",
                verified = true,
                actualState = if (enabled) "ON" else "OFF",
                methodUsed = "Already in requested state"
            )
        }

        var method = "BluetoothAdapter"

        if (ShizukuBridge.isReady()) {
            method = "Shizuku cmd bluetooth_manager"
            val cmd = if (enabled) "enable" else "disable"
            ShizukuBridge.runShellCommand("cmd bluetooth_manager $cmd")
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                if (enabled) adapter.enable() else adapter.disable()
            }
        }

        if (hasWriteSecureSettings(context)) {
            runCatching {
                Settings.Global.putInt(context.contentResolver, Settings.Global.BLUETOOTH_ON, if (enabled) 1 else 0)
            }
        }

        delay(1000)
        val actual = adapter.isEnabled
        if (actual == enabled) {
            return ConnectivityActionResult(
                feature = "bluetooth",
                requested = if (enabled) "ON" else "OFF",
                verified = true,
                actualState = if (actual) "ON" else "OFF",
                methodUsed = method
            )
        }

        var fallbackOpened = false
        if (openSettingsOnFallback) {
            fallbackOpened = openBluetoothSettings(context)
        }

        return ConnectivityActionResult(
            feature = "bluetooth",
            requested = if (enabled) "ON" else "OFF",
            verified = false,
            actualState = if (actual) "ON" else "OFF",
            methodUsed = method,
            fallbackOpened = fallbackOpened
        )
    }

    fun openInternetPanel(context: Context): Boolean {
        return runCatching {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openBluetoothSettings(context: Context): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
