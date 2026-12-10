package chat.vernam.chat

import android.content.Context
import chat.vernam.VernamStorage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties

/**
 * Which Signal linked device holds which pad share (SPEC-v0 2.10). The core numbers a pad's linked
 * devices itself (1, 2, ..., never reused); Signal numbers the account's devices on its own. This
 * file joins the two, so the pad screen can name a share's device and an unlink in Signal can
 * offer to revoke its shares.
 *
 * `no_backup/vernam/linked-shares.properties`: `<pad tag hex>:<pad device>` -> `<Signal device
 * id>;<its link time in ms, or empty>`. It holds no secret. A lost entry only loses the name: the
 * share itself is in the pad state.
 *
 * Signal reuses device ids after an unlink, so an entry names a device by its id AND its link time,
 * and an entry whose device Signal no longer lists is dropped ([prune]). The share then shows as
 * a share of no listed device, and can still be revoked.
 */
object VernamLinkedShares {
  private const val FILE = "linked-shares.properties"

  /** One share: the pad (by tag) and its device number there. */
  data class Share(val padTagHex: String, val padDevice: UInt)

  /** A Signal linked device: its id and its link time (`createdMillis`, null when Signal gave none). */
  data class SignalDevice(val id: Int, val createdMillis: Long?)

  private fun encode(d: SignalDevice) = "${d.id};${d.createdMillis ?: ""}"

  private fun decode(v: String?): SignalDevice? {
    val id = v?.substringBefore(';')?.toIntOrNull() ?: return null
    return SignalDevice(id, v.substringAfter(';', "").toLongOrNull())
  }

  private fun key(padTagHex: String, padDevice: UInt) = "$padTagHex:$padDevice"

  @JvmStatic
  @Synchronized
  fun put(context: Context, padTagHex: String, padDevice: UInt, signalDevice: SignalDevice) {
    val props = load(context)
    props.setProperty(key(padTagHex, padDevice), encode(signalDevice))
    save(context, props)
  }

  @JvmStatic
  @Synchronized
  fun remove(context: Context, padTagHex: String, padDevice: UInt) {
    val props = load(context)
    if (props.remove(key(padTagHex, padDevice)) != null) save(context, props)
  }

  /** The Signal device of a pad share, or null when it is not known. */
  @JvmStatic
  @Synchronized
  fun signalDeviceOf(context: Context, padTagHex: String, padDevice: UInt): SignalDevice? =
    decode(load(context).getProperty(key(padTagHex, padDevice)))

  /**
   * Drops every entry whose Signal device is not in [listed] (Signal's current list of linked
   * devices): an unlink this phone did not see, or "Not now" on the unlink prompt. A reused id
   * with a new link time does not match.
   */
  @JvmStatic
  @Synchronized
  fun prune(context: Context, listed: Collection<SignalDevice>) {
    val props = load(context)
    val keep = listed.toSet()
    val stale = props.stringPropertyNames().filter { decode(props.getProperty(it)) !in keep }
    if (stale.isEmpty()) return
    stale.forEach { props.remove(it) }
    save(context, props)
  }

  /** Drops every entry of Signal device id [signalDeviceId]: Signal unlinked it, so the id may come back for another device. */
  @JvmStatic
  @Synchronized
  fun removeSignalDevice(context: Context, signalDeviceId: Int) {
    val props = load(context)
    val stale = props.stringPropertyNames().filter { decode(props.getProperty(it))?.id == signalDeviceId }
    if (stale.isEmpty()) return
    stale.forEach { props.remove(it) }
    save(context, props)
  }

  /** Every share recorded for Signal device [signalDeviceId], in every pad. */
  @JvmStatic
  @Synchronized
  fun sharesOf(context: Context, signalDeviceId: Int): List<Share> {
    val props = load(context)
    return props.stringPropertyNames().mapNotNull { k ->
      if (decode(props.getProperty(k))?.id != signalDeviceId) return@mapNotNull null
      val tag = k.substringBefore(':')
      val device = k.substringAfter(':', "").toUIntOrNull() ?: return@mapNotNull null
      Share(tag, device)
    }
  }

  private fun file(context: Context) = File(VernamStorage.root(context), FILE)

  private fun load(context: Context): Properties {
    val props = Properties()
    val f = file(context)
    if (f.isFile) f.inputStream().use { props.load(it) }
    return props
  }

  private fun save(context: Context, props: Properties) {
    val f = file(context)
    f.parentFile?.mkdirs()
    val tmp = File(f.parentFile, "$FILE.tmp")
    FileOutputStream(tmp).use { out ->
      props.store(out, null)
      out.fd.sync()
    }
    if (!tmp.renameTo(f)) throw IOException("rename $tmp")
  }
}
