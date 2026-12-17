package chat.vernam.push

import chat.vernam.ffi.MollySocketCredentials
import chat.vernam.ffi.MollySocketDevice
import chat.vernam.ffi.PushEvent
import kotlinx.coroutines.runBlocking
import org.signal.core.util.Base64
import org.signal.core.util.Util
import org.signal.core.util.crypto.DeviceNameCipher
import org.signal.core.util.logging.Log
import org.signal.libsignal.net.RequestResult
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.util.KeyHelper
import org.signal.network.api.RegistrationApiV2
import org.signal.network.api.RegistrationApiV2.DeviceAttributes
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.crypto.ReentrantSessionLock
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobs.LinkedDeviceInactiveCheckJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.registration.data.RegistrationRepository
import org.whispersystems.signalservice.api.NetworkResultUtil
import org.whispersystems.signalservice.api.crypto.SignalSessionBuilder
import org.whispersystems.signalservice.api.push.SignalServiceAddress

/**
 * Creates and removes the MollySocket linked device from this phone (the primary), headless: no
 * QR code, no second phone. A port of the Molly fork's `MollySocketRepository.createDevice`
 * (Molly, https://github.com/mollyim/mollyim-android, `im/molly/unifiedpush/MollySocketRepository.kt`, AGPL-3.0-only), the same flow as
 * iOS `VernamMollySocketLinker`. The core asks for it with `PushAction.LinkDevice` and
 * `PushAction.UnlinkDevice`; this answers with the matching [PushEvent].
 *
 * The device registers with `fetchesMessages = true` and no push token, named "MollySocket"
 * (encrypted with the account key, so Signal's server never sees the name).
 */
object VernamMollySocketLinker {

  private val TAG = Log.tag(VernamMollySocketLinker::class.java)

  private const val DEVICE_NAME = "MollySocket"

  fun link(): PushEvent {
    if (!SignalStore.account.isPrimaryDevice) {
      return PushEvent.DeviceLinkFailed(notPrimary = true, reason = "only the primary device can create the MollySocket device")
    }
    return try {
      val password = Util.getSecret(18)
      val deviceId = runBlocking { registerDevice(password) }
      PushEvent.DeviceLinked(
        MollySocketCredentials(
          aci = SignalStore.account.requireAci().toString(),
          deviceId = deviceId.toUInt(),
          password = password,
        )
      )
    } catch (e: Exception) {
      Log.w(TAG, "Could not create the MollySocket device: ${e.javaClass.simpleName}")
      PushEvent.DeviceLinkFailed(notPrimary = false, reason = e.message ?: e.javaClass.simpleName)
    }
  }

  /** Removes the device. A device that is already gone counts as removed. */
  fun unlink(device: MollySocketDevice): PushEvent {
    if (!device.createdHere || !SignalStore.account.isPrimaryDevice) {
      return PushEvent.DeviceUnlinkFailed("only the primary device that created it can remove it")
    }
    return try {
      // Not LinkDeviceRepository.removeDevice: its hook offers to revoke pad shares, which a
      // MollySocket device never holds.
      when (val result = runBlocking { AppDependencies.linkDeviceApi.removeDevice(device.deviceId.toInt()) }) {
        is RequestResult.Success -> {
          LinkedDeviceInactiveCheckJob.enqueue()
          PushEvent.DeviceUnlinked
        }
        is RequestResult.RetryableNetworkError -> PushEvent.DeviceUnlinkFailed(result.networkError.javaClass.simpleName)
        is RequestResult.ApplicationError -> PushEvent.DeviceUnlinkFailed(result.cause.javaClass.simpleName)
        is RequestResult.NonSuccess -> PushEvent.DeviceUnlinkFailed("not removed")
      }
    } catch (e: Exception) {
      PushEvent.DeviceUnlinkFailed(e.javaClass.simpleName)
    }
  }

  private suspend fun registerDevice(password: String): Int {
    val verificationCode = AppDependencies.linkDeviceApi.getDeviceVerificationCode().successOrThrow()

    val registrationId = KeyHelper.generateRegistrationId(false)
    val encryptedDeviceName = DeviceNameCipher.encryptDeviceName(DEVICE_NAME.toByteArray(), SignalStore.account.aciIdentityKey)

    // Numberless accounts have no PNI; the service then omits its registration id and prekeys.
    val pniIdentityKey = SignalStore.account.pniIdentityKeyOrNull

    val attributes = DeviceAttributes(
      fetchesMessages = true,
      registrationId = registrationId,
      pniRegistrationId = pniIdentityKey?.let { RegistrationRepository.getPniRegistrationId() },
      name = Base64.encodeWithPadding(encryptedDeviceName),
      capabilities = RegistrationApiV2.AccountAttributes.Capabilities(
        storage = false,
        versionedExpirationTimer = true,
        attachmentBackfill = true,
        spqr = true,
        usernameChangeSyncMessage = true,
        optionalPhoneNumber = true,
      ),
    )

    val aciPreKeys = RegistrationRepository.generateSignedAndLastResortPreKeys(SignalStore.account.aciIdentityKey, SignalStore.account.aciPreKeys).let {
      RegistrationApiV2.PreKeyCollection(it.identityKey, it.signedPreKey, it.lastResortKyberPreKey)
    }
    val pniPreKeys = pniIdentityKey?.let { key ->
      RegistrationRepository.generateSignedAndLastResortPreKeys(key, SignalStore.account.pniPreKeys).let {
        RegistrationApiV2.PreKeyCollection(it.identityKey, it.signedPreKey, it.lastResortKyberPreKey)
      }
    }

    val result = AppDependencies.registrationApiV2.registerAsSecondaryDevice(
      Recipient.self().requireAci(),
      password,
      verificationCode.verificationCode,
      attributes,
      aciPreKeys,
      pniPreKeys,
      null, // never a push token: MollySocket fetches over its own websocket
    )

    return when (result) {
      is RequestResult.Success -> {
        val deviceId = result.result.deviceId
        SignalStore.account.isMultiDevice = true
        loadSessions(deviceId)
        deviceId
      }
      is RequestResult.NonSuccess -> {
        if (result.error is RegistrationApiV2.RegisterAsLinkedDeviceError.MaxLinkedDevices) {
          throw IllegalStateException("the account already has the maximum number of linked devices (${RemoteConfig.maxLinkedDevices})")
        }
        throw IllegalStateException("the server refused the linked device: ${result.error}")
      }
      is RequestResult.RetryableNetworkError -> throw result.networkError
      is RequestResult.ApplicationError -> throw result.cause
    }
  }

  /**
   * Builds sessions with the new device right away. Without them, when MollySocket is the only
   * linked device, `isMultiDevice` is true but no session exists, so a sync message goes out with
   * an empty list, the server answers 400 instead of 409, and sending stays stuck (Molly's note).
   */
  private fun loadSessions(deviceId: Int) {
    val self = SignalServiceAddress(Recipient.self().requireAci())
    val local = SignalProtocolAddress(self.identifier, deviceId)
    val store = AppDependencies.protocolStore.aci()
    val preKeys = NetworkResultUtil.toPreKeysLegacy(
      AppDependencies.keysApi.getPreKeysSync(destination = self, sealedSenderAccess = null, deviceId = deviceId)
    )
    for (preKey in preKeys) {
      val address = SignalProtocolAddress(self.identifier, preKey.deviceId)
      SignalSessionBuilder(ReentrantSessionLock.INSTANCE, SessionBuilder(store, address, local)).process(preKey)
    }
  }
}
