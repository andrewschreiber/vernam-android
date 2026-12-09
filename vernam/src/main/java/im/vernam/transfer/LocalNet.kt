package im.vernam.transfer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import im.vernam.R
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * The local network side of a pad transfer over TCP (SPEC-v0 5.10): the receiver's `ip:port`
 * hints, an Android LocalOnlyHotspot for two phones with no shared Wi-Fi, and joining that
 * hotspot on the sender. Every byte on these links is `vernam-transfer` ciphertext; the hotspot
 * passphrase only keeps strangers off the link.
 */
object LocalNet {
  private const val TAG = "VernamLocalNet"

  /**
   * `ip:port` hints for a listener bound to `0.0.0.0:port`: every up, non-loopback IPv4 address
   * (Wi-Fi, hotspot, USB tethering). IPv6 link-local addresses need a scope id that the peer
   * cannot use, so they are left out. Hotspot and tethering addresses come first.
   */
  @JvmStatic
  fun hints(port: Int): List<String> {
    val out = ArrayList<Pair<Int, String>>()
    try {
      for (nif in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
        if (!nif.isUp || nif.isLoopback) continue
        val rank = when {
          nif.name.startsWith("ap") || nif.name.startsWith("swlan") || nif.name.startsWith("wlan1") -> 0
          nif.name.startsWith("rndis") || nif.name.startsWith("usb") -> 1
          nif.name.startsWith("wlan") -> 2
          else -> 3
        }
        for (addr in nif.inetAddresses.toList()) {
          if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
            out += rank to "${addr.hostAddress}:$port"
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "interface list failed", e)
    }
    // Keep the QR small: the hint list is capped at 512 bytes by vernam-transfer.
    return out.sortedBy { it.first }.map { it.second }.distinct().take(6)
  }

  /** A running LocalOnlyHotspot. [stop] it when the transfer ends. */
  class Hotspot internal constructor(private val reservation: WifiManager.LocalOnlyHotspotReservation, val ssid: String, val passphrase: String) {
    fun stop() = reservation.close()
  }

  /**
   * Starts a LocalOnlyHotspot. Needs NEARBY_WIFI_DEVICES (Android 13+) or ACCESS_FINE_LOCATION
   * with location on (earlier). [done] gets the hotspot, or null and a reason, on the main thread.
   */
  @JvmStatic
  @Suppress("DEPRECATION")
  fun startHotspot(context: Context, done: (Hotspot?, String?) -> Unit) {
    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    if (wifi == null) {
      done(null, context.getString(R.string.vernam_net_no_wifi))
      return
    }
    try {
      wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
        override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
          var ssid: String? = null
          var pass: String? = null
          if (Build.VERSION.SDK_INT >= 30) {
            val c = reservation.softApConfiguration
            ssid = if (Build.VERSION.SDK_INT >= 33) c.wifiSsid?.toString()?.removeSurrounding("\"") else c.ssid
            pass = c.passphrase
          } else {
            val c = reservation.wifiConfiguration
            ssid = c?.SSID?.removeSurrounding("\"")
            pass = c?.preSharedKey?.removeSurrounding("\"")
          }
          if (ssid.isNullOrEmpty()) {
            reservation.close()
            done(null, context.getString(R.string.vernam_net_no_name))
          } else {
            done(Hotspot(reservation, ssid, pass.orEmpty()), null)
          }
        }

        override fun onFailed(reason: Int) {
          done(
            null,
            when (reason) {
              ERROR_NO_CHANNEL -> context.getString(R.string.vernam_net_no_channel)
              ERROR_TETHERING_DISALLOWED -> context.getString(R.string.vernam_net_disallowed)
              ERROR_INCOMPATIBLE_MODE -> context.getString(R.string.vernam_net_incompatible)
              else -> context.getString(R.string.vernam_net_failed, reason)
            }
          )
        }
      }, Handler(Looper.getMainLooper()))
    } catch (e: SecurityException) {
      done(null, context.getString(R.string.vernam_net_permission))
    } catch (e: IllegalStateException) {
      done(null, context.getString(R.string.vernam_net_running))
    }
  }

  /** A joined peer hotspot. [leave] it when the transfer ends: the whole app routes over it. */
  class Joined internal constructor(private val cm: ConnectivityManager, private val callback: ConnectivityManager.NetworkCallback) {
    fun leave() {
      cm.bindProcessToNetwork(null)
      try {
        cm.unregisterNetworkCallback(callback)
      } catch (_: IllegalArgumentException) {
      }
    }
  }

  /**
   * Joins the receiver's hotspot (Android 10+; the system asks the user to allow it), then binds
   * this process to it, so the native transfer socket goes there and not to mobile data.
   * [done] runs on the main thread with the joined network, or null and a reason. On Android 9
   * and older, the user joins it in Wi-Fi settings by hand (the screen shows name and password).
   */
  @JvmStatic
  fun joinHotspot(context: Context, ssid: String, passphrase: String, done: (Joined?, String?) -> Unit) {
    if (Build.VERSION.SDK_INT < 29) {
      done(null, context.getString(R.string.vernam_net_join_by_hand, ssid))
      return
    }
    val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
      if (passphrase.isNotEmpty()) setWpa2Passphrase(passphrase)
    }.build()
    val request = NetworkRequest.Builder()
      .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
      .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      .setNetworkSpecifier(spec)
      .build()
    val main = Handler(Looper.getMainLooper())
    var reported = false
    val callback = object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        cm.bindProcessToNetwork(network)
        main.post {
          if (!reported) {
            reported = true
            done(Joined(cm, this), null)
          }
        }
      }

      override fun onUnavailable() {
        main.post {
          if (!reported) {
            reported = true
            done(null, context.getString(R.string.vernam_net_join_failed, ssid))
          }
        }
      }
    }
    try {
      cm.requestNetwork(request, callback, 60_000)
    } catch (e: SecurityException) {
      done(null, context.getString(R.string.vernam_net_no_change_permission))
    }
  }
}
