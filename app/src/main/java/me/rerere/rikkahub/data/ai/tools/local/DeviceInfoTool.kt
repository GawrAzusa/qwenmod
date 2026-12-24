package me.rerere.rikkahub.data.ai.tools.local

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioManager
import android.app.NotificationManager
import android.os.Environment
import android.hardware.display.DisplayManager
import android.view.Display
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
import me.rerere.rikkahub.BuildConfig
import java.net.NetworkInterface
import java.util.Locale
import java.util.TimeZone

internal fun buildDeviceInfoTool(context: Context): Tool = Tool(
    name = "get_device_info",
    description = """
        Get the current device and system status snapshot: battery (level, charging, plug, temperature, health, saver mode),
        screen (on, locked, brightness, auto brightness, refresh rate, timeout, orientation),
        network (Wi-Fi/cellular/ethernet/VPN, connected, validated, metered, airplane mode, IP addresses),
        audio (music/ring/alarm volume, ringer mode, music playing), Do Not Disturb mode,
        device model, Android version, app version name/code, memory and storage usage (internal and shared storage), uptime.
        Use this when the user asks about battery, network, screen, volume, DND, app version or overall device status.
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
        batteryIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)
            ?.takeIf { it >= 0 }
            ?.let { put("health", batteryHealthName(it)) }
        batteryIntent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)
            ?.takeIf { it.isNotBlank() }
            ?.let { put("technology", it) }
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
        // r21: application context 的 display may be unavailable/throw; read from DisplayManager default display instead
        val refreshRate = runCatching {
            (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate
        }.getOrNull()
        refreshRate?.let { put("refresh_rate_hz", it) }
        runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT)
        }.getOrNull()?.let { put("screen_off_timeout_ms", it) }
        runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
        }.getOrNull()?.let { put("auto_rotate", it == 1) }
    })

    put("audio", buildJsonObject {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioManager != null) {
            put("music_volume", audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
            put("music_volume_max", audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            put("ring_volume", audioManager.getStreamVolume(AudioManager.STREAM_RING))
            put("ring_volume_max", audioManager.getStreamMaxVolume(AudioManager.STREAM_RING))
            put("alarm_volume", audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
            put("alarm_volume_max", audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM))
            put("ringer_mode", ringerModeName(audioManager.ringerMode))
            put("music_active", audioManager.isMusicActive)
        }
    })

    put("dnd", buildJsonObject {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val filter = runCatching { notificationManager?.currentInterruptionFilter }.getOrNull()
        put("enabled", filter != null && filter != NotificationManager.INTERRUPTION_FILTER_ALL)
        put("mode", interruptionFilterName(filter))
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
        val addresses = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                .flatMap { networkInterface ->
                    networkInterface.inetAddresses.toList()
                        .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
                        .map { "${it.hostAddress} (${networkInterface.name})" }
                }
        }.getOrDefault(emptyList())
        put("ip_addresses", kotlinx.serialization.json.JsonArray(addresses.map { kotlinx.serialization.json.JsonPrimitive(it) }))
    })

    put("device", buildJsonObject {
        put("manufacturer", Build.MANUFACTURER)
        put("model", Build.MODEL)
        put("android_release", Build.VERSION.RELEASE)
        put("sdk_int", Build.VERSION.SDK_INT)
        put("locale", Locale.getDefault().toLanguageTag())
        put("timezone", TimeZone.getDefault().id)
        put("security_patch", Build.VERSION.SECURITY_PATCH ?: "")
    })

    put("app_version_name", BuildConfig.VERSION_NAME)
    put("app_version_code", BuildConfig.VERSION_CODE.toIntOrNull() ?: 0)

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

    runCatching { StatFs(Environment.getExternalStorageDirectory().absolutePath) }.getOrNull()?.let { statFs ->
        put("shared_storage", buildJsonObject {
            put("total_mb", statFs.totalBytes / (1024 * 1024))
            put("available_mb", statFs.availableBytes / (1024 * 1024))
        })
    }

    put("uptime_seconds", SystemClock.elapsedRealtime() / 1000)
}

private fun ringerModeName(mode: Int): String = when (mode) {
    AudioManager.RINGER_MODE_SILENT -> "silent"
    AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
    AudioManager.RINGER_MODE_NORMAL -> "normal"
    else -> "unknown"
}

private fun interruptionFilterName(filter: Int?): String = when (filter) {
    NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
    NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
    NotificationManager.INTERRUPTION_FILTER_NONE -> "total_silence"
    NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms_only"
    else -> "unknown"
}

private fun batteryStatusName(status: Int): String = when (status) {
    BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
    BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
    BatteryManager.BATTERY_STATUS_FULL -> "full"
    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
    else -> "unknown"
}

private fun batteryHealthName(health: Int): String = when (health) {
    BatteryManager.BATTERY_HEALTH_GOOD -> "good"
    BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
    BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
    BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
    BatteryManager.BATTERY_HEALTH_COLD -> "cold"
    BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
    else -> "unknown"
}

private fun pluggedName(plugged: Int): String = when (plugged) {
    BatteryManager.BATTERY_PLUGGED_AC -> "ac"
    BatteryManager.BATTERY_PLUGGED_USB -> "usb"
    BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
    0 -> "none"
    else -> "other"
}