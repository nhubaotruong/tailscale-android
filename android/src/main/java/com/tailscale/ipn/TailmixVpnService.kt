// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import com.tailscale.ipn.util.TSLog
import libtailscale.Libtailscale
import libtailscale.Tunnel
import libtailscale.TunnelHost
import org.json.JSONException
import org.json.JSONObject
import java.net.InetAddress

/**
 * Runs the tailmix daemon in this process behind one VpnService interface.
 *
 * tailmix learns its addresses and routes after the engines start, but VpnService only
 * accepts them before establish(). So the service establishes a placeholder interface
 * that routes nothing, hands that descriptor to Go, and re-establishes with the real
 * configuration whenever the daemon asks for it.
 */
class TailmixVpnService : VpnService(), TunnelHost {
  companion object {
    const val ACTION_START = "com.tailscale.ipn.action.TAILMIX_START"
    private const val TAG = "TailmixVpnService"
    private const val CHANNEL_ID = "tailmix"
    private const val NOTIFICATION_ID = 4242
    private const val MTU = 1280
    private const val PLACEHOLDER_ADDRESS = "192.0.2.1"
  }

  @Volatile private var tunnel: Tunnel? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    startForeground(NOTIFICATION_ID, notification())
    startTunnel()
    // A restart without an intent cannot rebuild the daemon; the user starts it again.
    return START_NOT_STICKY
  }

  private fun startTunnel() {
    synchronized(this) {
      if (tunnel != null) return
      try {
        val fd = establish("", "")
        tunnel = Libtailscale.startTunnel(filesDir.absolutePath, "tailmix0", fd, this)
        Tailmix.attach(tunnel!!)
        TSLog.d(TAG, "tailmix started on fd $fd")
      } catch (e: Exception) {
        TSLog.e(TAG, "tailmix failed to start: $e")
        stopSelf()
      }
    }
  }

  override fun establish(addrs: String, routes: String): Long {
    val builder = Builder().setSession("tailmix").setMtu(MTU).setBlocking(false)
    val addresses = addrs.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (addresses.isEmpty()) {
      builder.addAddress(PLACEHOLDER_ADDRESS, 32)
    } else {
      addresses.forEach {
        val (address, length) = parsePrefix(it)
        builder.addAddress(address, length)
      }
    }
    routes.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach {
      val (address, length) = parsePrefix(it)
      builder.addRoute(address, length)
    }
    val descriptor =
        builder.establish() ?: throw IllegalStateException("VpnService refused the interface")
    return descriptor.detachFd().toLong()
  }

  /** Splits "10.0.0.2/32" into its address and prefix length. */
  private fun parsePrefix(prefix: String): Pair<InetAddress, Int> {
    val address = prefix.substringBefore('/')
    val length = prefix.substringAfter('/', "").toIntOrNull()
        ?: throw IllegalArgumentException("tailmix: bad prefix \"$prefix\"")
    return InetAddress.getByName(address) to length
  }

  override fun onDestroy() {
    Tailmix.detach()
    tunnel?.close()
    tunnel = null
    super.onDestroy()
  }

  private fun notification(): Notification {
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Tailmix", NotificationManager.IMPORTANCE_LOW))
    val open = PendingIntent.getActivity(this, 0, Intent(this, TailmixActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE)
    return Notification.Builder(this, CHANNEL_ID)
        .setContentTitle("Tailmix")
        .setContentText("Running")
        .setSmallIcon(R.drawable.ic_notification)
        .setContentIntent(open)
        .setOngoing(true)
        .build()
  }
}

/** Process-wide handle on the running tailmix daemon, for the UI. */
object Tailmix {
  private const val TAG = "Tailmix"

  @Volatile private var tunnel: Tunnel? = null

  fun attach(tunnel: Tunnel) {
    this.tunnel = tunnel
  }

  fun detach() {
    tunnel = null
  }

  fun running(): Boolean = tunnel != null

  /** Sends one control API call. Returns null when the daemon is down or refuses. */
  fun control(method: String, path: String, body: String = ""): String? {
    val current = tunnel ?: return null
    return try {
      current.control(method, path, body)
    } catch (e: Exception) {
      TSLog.e(TAG, "control $method $path failed: $e")
      null
    }
  }

  fun status(): JSONObject? =
      control("GET", "/v1/status")?.let {
        try {
          JSONObject(it)
        } catch (e: JSONException) {
          TSLog.e(TAG, "bad status JSON: $e")
          null
        }
      }

  fun addProfile(name: String): Boolean {
    val body = JSONObject().put("name", name).toString()
    return control("POST", "/v1/profiles", body) != null
  }

  fun setEnabled(name: String, enabled: Boolean): Boolean {
    val action = if (enabled) "enable" else "disable"
    return control("POST", "/v1/profiles/by-name/${Uri.encode(name)}/$action") != null
  }
}
