package com.homecam.app.net

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.homecam.core.health.TailnetAddress
import java.net.NetworkInterface
import java.net.SocketException

/** This phone's own Tailscale: whether it is up, and the ways to get it up. */
object Tailnet {
    private const val PACKAGE = "com.tailscale.ipn"

    /**
     * An up interface named `tun*` or `tailscale*` that carries a tailnet address. Null when
     * the interfaces cannot be listed: not knowing is not the same as absent.
     */
    fun present(): Boolean? = try {
        NetworkInterface.getNetworkInterfaces()?.asSequence()?.any { iface ->
            iface.isUp && tailnetName(iface.name) &&
                iface.inetAddresses.asSequence().any { TailnetAddress.isTailnet(it.address) }
        }
    } catch (_: SocketException) {
        null
    }

    fun installed(context: Context): Boolean = launchIntent(context) != null

    /**
     * Asks Tailscale to connect through the receiver it exposes to automation apps. Nothing
     * comes back, so the caller watches [present] and falls back to [open].
     */
    fun requestConnect(context: Context) {
        context.sendBroadcast(
            Intent("$PACKAGE.CONNECT_VPN")
                .setComponent(ComponentName(PACKAGE, "$PACKAGE.IPNReceiver"))
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
        )
    }

    fun open(context: Context) {
        launchIntent(context)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun launchIntent(context: Context): Intent? = context.packageManager.getLaunchIntentForPackage(PACKAGE)

    private fun tailnetName(name: String): Boolean = name.startsWith("tun") || name.startsWith("tailscale")
}
