package me.rerere.rikkahub.data.ai.tools.local

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.util.Locale
import java.util.TimeZone

internal fun buildDeviceInfoTool(context: Context): Tool = Tool(
    name = "get_device_info",
    description = """
        Get the current device and system status: battery (level, charging, plug, temperature, saver mode),
        screen (on, locked, brightness), network (Wi-Fi/cellular/ethernet, validated, metered, airplane mode),
        device model and Android version, memory and storage usage, uptime.
        Use this when the user asks about battery, network, screen or device status.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { }
        )
    },
    execute = {
        listOf(UIMessagePart.Text(readDeviceInfo(context).toString()))
    },
)

private fun readDeviceInfo(context: Context): JsonObject = buildJsonObject {
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    val batteryIntent = runCatching {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()

    put("battery", buildJsonObject {
        val rawLevel = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1)?.takeIf { it > 0 }
        val level = if (rawLevel != null && scale != null) {
            (rawLevel * 100.0 / scale).toInt()
        } else {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        }
        level?.let { put("level_percent", it) }
        put("charging", batteryManager?.isCharging ?: (batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING))
        batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)?.let { put("status", batteryStatusName(it)) }
        batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { put("plugged", pluggedName(it)) }
        batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }
            ?.let { put("temperature_c", it / 10.0) }
        batteryIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
            ?.takeIf { it > 0 }
            ?.let { put("voltage_mv", it) }
        put("saver_mode", powerManager?.isPowerSaveMode ?: false)
    })

    put("screen", buildJsonObject {
        put("on", powerManager?.isInteractive ?: false)
        put("locked", keyguardManager?.isKeyguardLocked ?: false)
        val brightness = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull()
        brightness?.let { put("brightness", it) }
        val brightnessMode = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrNull()
        brightnessMode?.let {
            put("brightness_auto", it == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        }
        val metrics = context.resources.displayMetrics
        put("width_px", metrics.widthPixels)
        put("height_px", metrics.heightPixels)
        put("density_dpi", metrics.densityDpi)
        put(
            "orientation",
            if (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
        )
    })

    val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    val networkCapabilities = if (connectivityManager != null) {
        connectivityManager.activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
    } else {
        null
    }
    put("network", buildJsonObject {
        val transport = when {
            networkCapabilities == null -> "none"
            networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
            else -> "other"
        }
        put("type", transport)
        put("connected", networkCapabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
        put("validated", networkCapabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        connectivityManager?.let { put("metered", it.isActiveNetworkMetered) }
        val airplaneMode = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0)
        }.getOrDefault(0)
        put("airplane_mode", airplaneMode == 1)
    })

    put("device", buildJsonObject {
        put("manufacturer", Build.MANUFACTURER)
        put("model", Build.MODEL)
        put("android_release", Build.VERSION.RELEASE)
        put("sdk_int", Build.VERSION.SDK_INT)
        put("locale", Locale.getDefault().toLanguageTag())
        put("timezone", TimeZone.getDefault().id)
    })

    val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    if (activityManager != null) {
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        put("memory", buildJsonObject {
            put("total_mb", memoryInfo.totalMem / (1024 * 1024))
            put("available_mb", memoryInfo.availMem / (1024 * 1024))
            put("low_memory", memoryInfo.lowMemory)
        })
    }

    runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull()?.let { statFs ->
        put("storage", buildJsonObject {
            put("total_mb", statFs.totalBytes / (1024 * 1024))
            put("available_mb", statFs.availableBytes / (1024 * 1024))
        })
    }

    put("uptime_seconds", SystemClock.elapsedRealtime() / 1000)
}

private fun batteryStatusName(status: Int): String = when (status) {
    BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
    BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
    BatteryManager.BATTERY_STATUS_FULL -> "full"
    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
    else -> "unknown"
}

private fun pluggedName(plugged: Int): String = when (plugged) {
    BatteryManager.BATTERY_PLUGGED_AC -> "ac"
    BatteryManager.BATTERY_PLUGGED_USB -> "usb"
    BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
    0 -> "none"
    else -> "other"
}