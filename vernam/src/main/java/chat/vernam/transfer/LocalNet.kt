package chat.vernam.transfer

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
import android.provider.Settings
import android.util.Log
import chat.vernam.R
import chat.vernam.ffi.transferAddressAllowed
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface

/**
 * The local network side of a pad transfer over TCP (SPEC-v0 5.10 to 5.12): which interfaces may
 * carry one, the receiver's bind addresses and `ip:port` hints, an Android LocalOnlyHotspot for two
 * phones with no shared Wi-Fi, and joining that hotspot on the sender. Every byte on these links is
 * `vernam-transfer` ciphertext; the hotspot passphrase only keeps strangers off the link.
 *
 * **Local links only (SPEC-v0 5.11, Andrew 2026-12-09).** Pad material never crosses the internet.
 * Only Wi-Fi, this phone's hotspot and wired links (a USB-C Ethernet adapter, USB tethering) are
 * used; cellular, VPN and every other interface are never advertised or bound. The core refuses
 * any non-local address too ([transferAddressAllowed]), but a VPN on a private range passes that
 * check, so this interface filter is required, not a convenience.
 */
object LocalNet {
  private const val TAG = "VernamLocalNet"

  /** The kind of a local link, in hint order: a cable first, then a hotspot, then Wi-Fi. */
  enum class Kind { WIRED, HOTSPOT, WIFI }

  /** An up interface that may carry a transfer, with its allowed addresses (IPv4 first). */
  class Link(val name: String, val index: Int, val kind: Kind, val addresses: List<InterfaceAddress>)

  /** One receiver endpoint: the host to bind, and the host to put in the QR or show for typing. */
  class Endpoint(private val bindHost: String, private val hintHost: String, val link: Link) {
    fun bind(port: Int) = "$bindHost:$port"
    fun hint(port: Int) = "$hintHost:$port"
  }

  /** No interface name prefix of a VPN, a cellular modem or a tunnel is ever used. */
  private val DENY_PREFIXES = listOf("tun", "tap", "ppp", "ipsec", "wg", "rmnet", "ccmni", "clat", "v4-", "dummy", "p2p", "ifb", "sit", "ip6tnl", "gre", "lo")
  private val WIRED_PREFIXES = listOf("eth", "usb", "rndis", "ncm")
  private val HOTSPOT_PREFIXES = listOf("ap", "swlan")
  private val IP_LITERAL = Regex("^([0-9]{1,3}(\\.[0-9]{1,3}){3}|[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*)$")

  /**
   * The kind of interface [name], or null when it must not carry a transfer. [excluded] are the
   * interfaces of VPN and cellular networks, [wired] those of Ethernet and USB networks and [wifi]
   * those of Wi-Fi client networks (all from ConnectivityManager). Pure, for the unit test.
   */
  @JvmStatic
  fun kindOf(name: String, excluded: Set<String>, wired: Set<String>, wifi: Set<String>): Kind? = when {
    name in excluded -> null
    DENY_PREFIXES.any { name.startsWith(it) } -> null
    name in wired || WIRED_PREFIXES.any { name.startsWith(it) } -> Kind.WIRED
    HOTSPOT_PREFIXES.any { name.startsWith(it) } -> Kind.HOTSPOT
    name in wifi -> Kind.WIFI
    // wlan1 with no Wi-Fi client network on it is the hotspot on many phones.
    name.startsWith("wlan1") -> Kind.HOTSPOT
    name.startsWith("wlan") -> Kind.WIFI
    else -> null
  }

  private class Networks(val excluded: Set<String>, val wired: Set<String>, val wifi: Set<String>)

  @Suppress("DEPRECATION")
  private fun networks(context: Context): Networks {
    val excluded = HashSet<String>()
    val wired = HashSet<String>()
    val wifi = HashSet<String>()
    val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return Networks(excluded, wired, wifi)
    try {
      for (n in cm.allNetworks) {
        val caps = cm.getNetworkCapabilities(n) ?: continue
        val name = cm.getLinkProperties(n)?.interfaceName ?: continue
        when {
          caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> excluded += name
          isWired(caps) -> wired += name
          caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> wifi += name
        }
      }
    } catch (e: SecurityException) {
      Log.w(TAG, "network list refused", e)
    }
    return Networks(excluded, wired, wifi)
  }

  private fun isWired(caps: NetworkCapabilities): Boolean =
    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
      (Build.VERSION.SDK_INT >= 31 && caps.hasTransport(NetworkCapabilities.TRANSPORT_USB))

  /** The up interfaces that may carry a transfer, cable first, each with its allowed addresses. */
  @JvmStatic
  fun links(context: Context): List<Link> {
    val nets = networks(context)
    val out = ArrayList<Link>()
    try {
      for (nif in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
        if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
        val kind = kindOf(nif.name, nets.excluded, nets.wired, nets.wifi) ?: continue
        val addrs = nif.interfaceAddresses.filter { ia ->
          val a = ia.address
          // Global IPv6 is refused by the core; the core's policy decides the rest.
          a != null && !a.isLoopbackAddress && (a is Inet4Address || a.isLinkLocalAddress || isUla(a)) && transferAddressAllowed(plain(a))
        }.sortedBy { if (it.address is Inet4Address) 0 else 1 }
        if (addrs.isNotEmpty()) out += Link(nif.name, nif.index, kind, addrs)
      }
    } catch (e: Exception) {
      Log.w(TAG, "interface list failed", e)
    }
    return out.sortedBy { it.kind.ordinal }
  }

  private fun isUla(a: InetAddress) = a is Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc

  /** The address as a literal with no `%zone`. */
  private fun plain(a: InetAddress): String = InetAddress.getByAddress(a.address).hostAddress ?: ""

  /**
   * The receiver's endpoints on [links]: IPv4 as `a.b.c.d`, IPv6 as `[addr]` in the hint and
   * `[addr%index]` in the bind for a link-local one (the hint never carries a zone; the sender tries
   * its own interface indexes). At most [max], because the hint list is capped at 512 bytes by
   * vernam-transfer. A link-local IPv4 address (`169.254/16`, typical of a cable) needs no index.
   */
  @JvmStatic
  fun endpoints(links: List<Link>, max: Int = 6): List<Endpoint> =
    links.flatMap { link ->
      link.addresses.map { ia ->
        val a = ia.address
        if (a is Inet4Address) {
          Endpoint(plain(a), plain(a), link)
        } else {
          val zone = if (a.isLinkLocalAddress) "%${link.index}" else ""
          Endpoint("[${plain(a)}$zone]", "[${plain(a)}]", link)
        }
      }
    }.distinctBy { it.hint(0) }.take(max)

  /**
   * Is the host of a typed `ip:port` hint on one of [links]: inside one of their subnets, or
   * link-local (which only reaches the peer over a link of this phone)? Text that is not an IP
   * literal is false.
   */
  @JvmStatic
  fun onLink(links: List<Link>, hint: String): Boolean {
    val host = hint.trim().let { h ->
      when {
        h.startsWith("[") -> h.substringAfter('[').substringBefore(']')
        h.count { it == ':' } == 1 -> h.substringBefore(':')
        else -> h
      }
    }.substringBefore('%')
    // An IP literal only: getByName would resolve a host name over DNS.
    if (!IP_LITERAL.matches(host)) return false
    val ip = try {
      InetAddress.getByName(host)
    } catch (e: Exception) {
      return false
    }
    if (ip.isLinkLocalAddress) return links.isNotEmpty()
    return links.any { l -> l.addresses.any { sameSubnet(it, ip) } }
  }

  private fun sameSubnet(ia: InterfaceAddress, ip: InetAddress): Boolean {
    val a = ia.address.address
    val b = ip.address
    if (a.size != b.size) return false
    var bits = ia.networkPrefixLength.toInt().coerceIn(0, a.size * 8)
    var i = 0
    while (bits > 0) {
      val mask = if (bits >= 8) 0xff else (0xff shl (8 - bits)) and 0xff
      if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
      bits -= 8
      i++
    }
    return true
  }

  /** Interface indexes to try for an IPv6 link-local hint (`TransferOptions.linkLocalScopes`), cable first. */
  @JvmStatic
  fun linkLocalScopes(links: List<Link>): List<UInt> = links.map { it.index.toUInt() }.distinct()

  /**
   * Is a transfer's local address ([chat.vernam.ffi.TransferRoute.localAddress]) on one of [links]? A route on no
   * local link went through a VPN or a mobile network.
   */
  @JvmStatic
  fun linkOf(links: List<Link>, localAddress: String): Link? {
    val ip = try {
      InetAddress.getByName(localAddress.substringBefore('%').removeSurrounding("[", "]"))
    } catch (e: Exception) {
      return null
    }
    return links.firstOrNull { l -> l.addresses.any { it.address.address.contentEquals(ip.address) } }
  }

  /** True when a cable link (Ethernet adapter, USB tethering, a USB network) is up with an address. */
  @JvmStatic
  fun wiredUp(context: Context): Boolean = links(context).any { it.kind == Kind.WIRED }

  /** True when a VPN is up. A VPN on a private range would pass the core's address check. */
  @JvmStatic
  @Suppress("DEPRECATION")
  fun vpnUp(context: Context): Boolean {
    val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return false
    return try {
      cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    } catch (e: SecurityException) {
      false
    }
  }

  /** True when airplane mode is on (the cable keeps working; Wi-Fi and mobile data stop unless turned back on). */
  @JvmStatic
  fun airplaneModeOn(context: Context): Boolean =
    Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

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
