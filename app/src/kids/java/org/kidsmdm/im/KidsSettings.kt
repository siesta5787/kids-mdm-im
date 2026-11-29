/*
 * Kids MDM IM: parental settings storage.
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.kidsmdm.im

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.kidsmdm.im.push.KidsPush
import org.signal.core.models.recipients.RecipientId

/**
 * Parental settings, kept in their own private preferences file instead of Signal's key-value
 * store, so Signal's SignalStore needs no changes. Not included in Signal backups: these belong to
 * this install. Values are read through this object only; [KidsManagedConfig] writes the ones set
 * from kid-phone-server.
 */
object KidsSettings {
  private const val FILE = "kidsmdm_settings"

  private const val PIN_HASH = "parental_pin.hash"
  private const val SERVER_PIN_HASH = "parental_pin.server_hash"
  private const val SERVER_PIN_SALT = "parental_pin.server_salt"
  private const val BLOCK_VOICE_CALLS = "call_blocking.block_voice"
  private const val BLOCK_VIDEO_CALLS = "call_blocking.block_video"
  private const val APPROVED_CONTACTS_ONLY = "contacts.approved_only"
  private const val APPROVED_CONTACTS = "contacts.approved"
  private const val STORIES_DEFAULT_APPLIED = "defaults.stories_off_applied"
  private const val PUSH_METHOD = "push.method"
  private const val MOLLYSOCKET_URL = "push.mollysocket_url"

  @Volatile
  private var prefs: SharedPreferences? = null

  fun init(context: Context) {
    prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
  }

  private fun requirePrefs(): SharedPreferences = prefs ?: error("KidsSettings.init was not called")

  var pinHash: String?
    get() = requirePrefs().getString(PIN_HASH, null)
    set(value) = requirePrefs().edit { putString(PIN_HASH, value) }

  /** The launcher's offline override PIN (hex PBKDF2), see [org.kidsmdm.im.pin.KidsPin]. */
  val serverPinHash: String?
    get() = requirePrefs().getString(SERVER_PIN_HASH, null)

  val serverPinSalt: String?
    get() = requirePrefs().getString(SERVER_PIN_SALT, null)

  fun setServerPin(hashHex: String?, saltHex: String?) {
    requirePrefs().edit {
      putString(SERVER_PIN_HASH, hashHex)
      putString(SERVER_PIN_SALT, saltHex)
    }
  }

  var blockVoiceCalls: Boolean
    get() = prefs?.getBoolean(BLOCK_VOICE_CALLS, false) ?: false
    set(value) = requirePrefs().edit { putBoolean(BLOCK_VOICE_CALLS, value) }

  var blockVideoCalls: Boolean
    get() = prefs?.getBoolean(BLOCK_VIDEO_CALLS, false) ?: false
    set(value) = requirePrefs().edit { putBoolean(BLOCK_VIDEO_CALLS, value) }

  /** See [KidsApprovedContacts]. Off until the parent has added people and turns it on. */
  var approvedContactsOnly: Boolean
    get() = prefs?.getBoolean(APPROVED_CONTACTS_ONLY, false) ?: false
    set(value) = requirePrefs().edit { putBoolean(APPROVED_CONTACTS_ONLY, value) }

  /** Stored as "recipientId|number or username". */
  var approvedContacts: List<ApprovedContact>
    get() = prefs?.getStringSet(APPROVED_CONTACTS, emptySet()).orEmpty()
      .map { ApprovedContact(RecipientId.from(it.substringBefore('|')), it.substringAfter('|')) }
      .sortedBy { it.label.lowercase() }
    set(value) = requirePrefs().edit { putStringSet(APPROVED_CONTACTS, value.map { "${it.id.serialize()}|${it.label}" }.toSet()) }

  /** See [KidsDefaults]. */
  var storiesDefaultApplied: Boolean
    get() = prefs?.getBoolean(STORIES_DEFAULT_APPLIED, false) ?: false
    set(value) = requirePrefs().edit { putBoolean(STORIES_DEFAULT_APPLIED, value) }

  /** How new messages arrive; null until chosen (see [KidsPush]). */
  var pushMethod: KidsPush.Method?
    get() = prefs?.getString(PUSH_METHOD, null)?.let { runCatching { KidsPush.Method.valueOf(it) }.getOrNull() }
    set(value) = requirePrefs().edit { putString(PUSH_METHOD, value?.name) }

  /** The MollySocket server's address, e.g. https://pi.example.ts.net:8443. */
  var mollySocketUrl: String?
    get() = prefs?.getString(MOLLYSOCKET_URL, null)
    set(value) = requirePrefs().edit { putString(MOLLYSOCKET_URL, value) }
}
