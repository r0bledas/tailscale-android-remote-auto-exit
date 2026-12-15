package com.example.tailscaleautoexit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

object TailscaleController {
    private const val TAILSCALE_PACKAGE = "com.tailscale.ipn"
    private const val TAILSCALE_RECEIVER = "com.tailscale.ipn.IPNReceiver"

    private const val ACTION_CONNECT_VPN = "com.tailscale.ipn.CONNECT_VPN"
    private const val ACTION_DISCONNECT_VPN = "com.tailscale.ipn.DISCONNECT_VPN"
    private const val ACTION_USE_EXIT_NODE = "com.tailscale.ipn.USE_EXIT_NODE"

    fun isTailscaleInstalled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    TAILSCALE_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(TAILSCALE_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun connectVpn(context: Context) {
        sendTailscaleBroadcast(context, ACTION_CONNECT_VPN)
    }

    fun disconnectVpn(context: Context) {
        sendTailscaleBroadcast(context, ACTION_DISCONNECT_VPN)
    }

    /**
     * Enables an exit node by its MagicDNS name or Tailscale node name.
     * Passing an empty/blank string clears the exit node in Tailscale.
     */
    fun setExitNode(context: Context, exitNodeName: String) {
        val intent = Intent(ACTION_USE_EXIT_NODE).apply {
            component = ComponentName(TAILSCALE_PACKAGE, TAILSCALE_RECEIVER)
            if (exitNodeName.isNotBlank()) {
                putExtra("exitNode", exitNodeName.trim())
            }
        }
        context.sendBroadcast(intent)
    }

    private fun sendTailscaleBroadcast(context: Context, action: String) {
        val intent = Intent(action).apply {
            component = ComponentName(TAILSCALE_PACKAGE, TAILSCALE_RECEIVER)
        }
        context.sendBroadcast(intent)
    }
}
