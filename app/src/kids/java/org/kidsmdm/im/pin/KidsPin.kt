/*
 * Kids MDM IM: the local parental PIN.
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.kidsmdm.im.pin

import org.kidsmdm.im.KidsSettings
import org.signal.core.util.Hex
import org.signal.core.util.PinHashUtil
import org.signal.core.util.logging.Log
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * A local-only PIN, independent of the Signal account PIN, verified offline. Stored hashed in
 * [KidsSettings]: either set on the phone (Signal's own local PIN hashing) or the launcher's
 * offline override PIN from kid-phone-server ([setFromServer], PBKDF2), whichever came last.
 */
object KidsPin {
  private val TAG = Log.tag(KidsPin::class.java)

  const val MIN_LENGTH = 4

  /** Must match kid-phone-server's security::hash_pin and the launcher's OfflineOverride. */
  private const val SERVER_PIN_ROUNDS = 210_000
  private const val SERVER_PIN_BITS = 256

  val isSet: Boolean
    get() = KidsSettings.pinHash != null || KidsSettings.serverPinHash != null

  /** Slow (key stretching): call off the main thread. */
  fun verify(candidate: String): Boolean {
    val serverHash = KidsSettings.serverPinHash
    val serverSalt = KidsSettings.serverPinSalt
    if (serverHash != null && serverSalt != null) {
      return try {
        val spec = PBEKeySpec(candidate.toCharArray(), Hex.fromStringCondensed(serverSalt), SERVER_PIN_ROUNDS, SERVER_PIN_BITS)
        val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        MessageDigest.isEqual(actual, Hex.fromStringCondensed(serverHash))
      } catch (e: Exception) {
        Log.w(TAG, "Couldn't check the PIN from the server", e)
        false
      }
    }
    val hash = KidsSettings.pinHash ?: return false
    return PinHashUtil.verifyLocalPinHash(hash, candidate)
  }

  /** Slow (key stretching): call off the main thread. */
  fun set(pin: String) {
    KidsSettings.pinHash = PinHashUtil.localPinHash(pin)
    KidsSettings.setServerPin(null, null)
  }

  /** The launcher's offline override PIN: hex PBKDF2-HMAC-SHA256 hash and salt. */
  fun setFromServer(hashHex: String, saltHex: String) {
    KidsSettings.setServerPin(hashHex, saltHex)
    KidsSettings.pinHash = null
  }
}
