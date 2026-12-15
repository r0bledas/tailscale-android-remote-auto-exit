package com.example.tailscaleautoexit

import android.content.Context

class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("tailscale_auto_exit", Context.MODE_PRIVATE)

    var isEnabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = prefs.edit().putBoolean("enabled", value).apply()

    var runAsExitNodeMode: Boolean
        get() = prefs.getBoolean("run_as_exit_node_mode", true)
        set(value) = prefs.edit().putBoolean("run_as_exit_node_mode", value).apply()

    var exitNodeName: String
        get() = prefs.getString("exit_node_name", "") ?: ""
        set(value) = prefs.edit().putString("exit_node_name", value.trim()).apply()

    var cellularExitNodeName: String
        get() = prefs.getString("cellular_exit_node_name", "") ?: ""
        set(value) = prefs.edit().putString("cellular_exit_node_name", value.trim()).apply()

    var connectVpnOnTrigger: Boolean
        get() = prefs.getBoolean("connect_vpn_on_trigger", true)
        set(value) = prefs.edit().putBoolean("connect_vpn_on_trigger", value).apply()

    var disconnectVpnOnExit: Boolean
        get() = prefs.getBoolean("disconnect_vpn_on_exit", false)
        set(value) = prefs.edit().putBoolean("disconnect_vpn_on_exit", value).apply()

    var exitNodeGraceMinutes: Int
        get() = prefs.getInt("exit_node_grace_minutes", 0).coerceIn(0, 120)
        set(value) = prefs.edit().putInt("exit_node_grace_minutes", value.coerceIn(0, 120)).apply()

    var requireCharging: Boolean
        get() = prefs.getBoolean("require_charging", true)
        set(value) = prefs.edit().putBoolean("require_charging", value).apply()

    var triggerOnWifi: Boolean
        get() = prefs.getBoolean("trigger_on_wifi", true)
        set(value) = prefs.edit().putBoolean("trigger_on_wifi", value).apply()

    var triggerOnCellular: Boolean
        get() = prefs.getBoolean("trigger_on_cellular", false)
        set(value) = prefs.edit().putBoolean("trigger_on_cellular", value).apply()

    var minBatteryPercent: Int
        get() = prefs.getInt("min_battery_percent", 0).coerceIn(0, 100)
        set(value) = prefs.edit().putInt("min_battery_percent", value.coerceIn(0, 100)).apply()

    var webPanelEnabled: Boolean
        get() = prefs.getBoolean("web_panel_enabled", true)
        set(value) = prefs.edit().putBoolean("web_panel_enabled", value).apply()

    var webPanelPort: Int
        get() = prefs.getInt("web_panel_port", 8765).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt("web_panel_port", value.coerceIn(1024, 65535)).apply()

    var webPanelPin: String
        get() = prefs.getString("web_panel_pin", "") ?: ""
        set(value) = prefs.edit().putString("web_panel_pin", value.trim()).apply()

    var chargeAlertEnabled: Boolean
        get() = prefs.getBoolean("charge_alert_enabled", false)
        set(value) = prefs.edit().putBoolean("charge_alert_enabled", value).apply()

    var chargeAlertPercent: Int
        get() = prefs.getInt("charge_alert_percent", 80).coerceIn(50, 100)
        set(value) = prefs.edit().putInt("charge_alert_percent", value.coerceIn(50, 100)).apply()

    val shouldRunService: Boolean
        get() = isEnabled || webPanelEnabled || chargeAlertEnabled
}
