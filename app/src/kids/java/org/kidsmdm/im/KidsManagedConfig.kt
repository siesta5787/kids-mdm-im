/*
 * Kids MDM IM: parental controls set from kid-phone-server.
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.kidsmdm.im

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.content.SharedPreferences
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import org.json.JSONArray
import org.kidsmdm.im.pin.KidsPin
import org.kidsmdm.im.push.KidsPush
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.util.concurrent.Executors

/**
 * Reads the parental controls the launcher (kids-launcher-mdm, Device Owner) passes on from the
 * server's Messenger page, as Android managed configuration. Only a Device Owner can set it, so
 * the kid can't. Keys are a contract with the launcher's `AppEnforcer.applyMessengerConfig`.
 *
 * "Last change wins": everything is applied when `revision` changes (the parent saved the page),
 * and the PIN when its hash changes; a change made in Parental controls on the phone afterwards
 * stays until then. Missing on/off keys mean "set on the phone". The server's contact list is
 * merged: its people are added (looked up on Signal), ones an earlier save sent that are gone now
 * are removed, and people added on the phone are left alone.
 */
object KidsManagedConfig {
  private val TAG = Log.tag(KidsManagedConfig::class.java)

  private const val KEY_REVISION = "revision"
  private const val KEY_PIN_HASH = "pin_hash"
  private const val KEY_PIN_SALT = "pin_salt"
  private const val KEY_BLOCK_VOICE_CALLS = "block_voice_calls"
  private const val KEY_BLOCK_VIDEO_CALLS = "block_video_calls"
  private const val KEY_APPROVED_CONTACTS_ONLY = "approved_contacts_only"
  private const val KEY_APPROVED_CONTACTS = "approved_contacts"
  private const val KEY_MOLLYSOCKET_URL = "mollysocket_url"

  private const val FILE = "kidsmdm_managed"
  private const val APPLIED_REVISION = "applied.revision"
  private const val APPLIED_PIN = "applied.pin"

  /** Server contacts already on the list, "address|recipientId". */
  private const val SERVER_CONTACTS = "server.contacts"

  /** Server contacts still to look up, "address|label". */
  private const val PENDING_CONTACTS = "server.pending"

  /** Contact changes and lookups (network) run here, one at a time. */
  private val executor = Executors.newSingleThreadExecutor()

  private lateinit var application: Application
  private lateinit var prefs: SharedPreferences

  fun init(application: Application) {
    this.application = application
    prefs = application.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    // Only sent to registered receivers, never to the manifest: read again at every start too.
    ContextCompat.registerReceiver(
      application,
      object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = apply()
      },
      IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED),
      ContextCompat.RECEIVER_NOT_EXPORTED
    )
  }

  /**
   * Applies anything new. Main thread, after Signal's Application.onCreate: at start, on a
   * change, and when the main screen opens (so a server push setting lands before the first-run
   * push prompt, and contacts are looked up once registered).
   */
  fun apply() {
    val restrictions = try {
      application.getSystemService(RestrictionsManager::class.java)?.applicationRestrictions
    } catch (e: Exception) {
      Log.w(TAG, "Couldn't read managed configuration", e)
      null
    } ?: return

    applyPin(restrictions)

    val revision = restrictions.getString(KEY_REVISION)
    // Waits for registration: the push setting needs the account, contacts need Signal lookups.
    if (revision != null && revision != prefs.getString(APPLIED_REVISION, null) && SignalStore.account.isRegistered) {
      Log.i(TAG, "Applying parental controls from the server (revision $revision)")
      if (restrictions.containsKey(KEY_BLOCK_VOICE_CALLS)) KidsSettings.blockVoiceCalls = restrictions.getBoolean(KEY_BLOCK_VOICE_CALLS)
      if (restrictions.containsKey(KEY_BLOCK_VIDEO_CALLS)) KidsSettings.blockVideoCalls = restrictions.getBoolean(KEY_BLOCK_VIDEO_CALLS)
      if (restrictions.containsKey(KEY_APPROVED_CONTACTS_ONLY)) KidsSettings.approvedContactsOnly = restrictions.getBoolean(KEY_APPROVED_CONTACTS_ONLY)
      restrictions.getString(KEY_MOLLYSOCKET_URL)?.takeIf { it.isNotBlank() }?.let { url ->
        if (KidsSettings.pushMethod != KidsPush.Method.UNIFIEDPUSH || KidsSettings.mollySocketUrl != url) {
          KidsPush.setMethod(KidsPush.Method.UNIFIEDPUSH, url)
        }
      }
      val contacts = parseContacts(restrictions.getString(KEY_APPROVED_CONTACTS))
      executor.execute { mergeContacts(contacts) }
      prefs.edit { putString(APPLIED_REVISION, revision) }
    }

    if (SignalStore.account.isRegistered) {
      executor.execute { lookUpPending() }
    }
  }

  /** The launcher's offline override PIN becomes the parental PIN whenever it changes. */
  private fun applyPin(restrictions: Bundle) {
    val hash = restrictions.getString(KEY_PIN_HASH)
    val salt = restrictions.getString(KEY_PIN_SALT)
    if (hash.isNullOrEmpty() || salt.isNullOrEmpty()) {
      // Cleared on the server: the current PIN stays.
      prefs.edit { remove(APPLIED_PIN) }
      return
    }
    val applied = "$hash:$salt"
    if (applied == prefs.getString(APPLIED_PIN, null)) return
    Log.i(TAG, "Using the parental PIN from the server")
    KidsPin.setFromServer(hash, salt)
    prefs.edit { putString(APPLIED_PIN, applied) }
  }

  private data class ServerContact(val address: String, val label: String) {
    /** Shown under the Signal name in Approved contacts. */
    val displayLabel: String get() = if (label.isBlank()) address else "$label ($address)"
  }

  private fun parseContacts(json: String?): List<ServerContact> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
      val array = JSONArray(json)
      (0 until array.length()).mapNotNull { i ->
        val item = array.optJSONObject(i) ?: return@mapNotNull null
        val address = item.optString("address").trim()
        if (address.isEmpty()) null else ServerContact(address, item.optString("label").trim())
      }.distinctBy { it.address }
    } catch (e: Exception) {
      Log.w(TAG, "Couldn't read the approved contacts from the server", e)
      emptyList()
    }
  }

  private fun mergeContacts(desired: List<ServerContact>) {
    val wanted = desired.associateBy { it.address }
    val resolved = readMap(SERVER_CONTACTS)
    val pending = readMap(PENDING_CONTACTS)

    val removedIds = resolved.filterKeys { it !in wanted }.values.map { RecipientId.from(it) }.toSet()
    resolved.keys.retainAll(wanted.keys)
    pending.keys.retainAll(wanted.keys)

    // People an earlier save sent stay on the list (put back if removed on the phone), with the
    // name from this save; everyone else is looked up.
    var list = KidsSettings.approvedContacts.filter { it.id !in removedIds }
    for (contact in desired) {
      val id = resolved[contact.address]?.let { RecipientId.from(it) }
      if (id == null) {
        pending[contact.address] = contact.label
      } else {
        list = list.filter { it.id != id } + ApprovedContact(id, contact.displayLabel)
      }
    }
    KidsSettings.approvedContacts = list
    writeMap(SERVER_CONTACTS, resolved)
    writeMap(PENDING_CONTACTS, pending)
    Log.i(TAG, "Approved contacts from the server: ${wanted.size} (${pending.size} to look up, ${removedIds.size} removed)")
  }

  private fun lookUpPending() {
    val pending = readMap(PENDING_CONTACTS)
    if (pending.isEmpty()) return
    val resolved = readMap(SERVER_CONTACTS)
    for ((address, label) in pending.toMap()) {
      when (val result = KidsApprovedContacts.lookUp(address)) {
        is KidsApprovedContacts.LookupResult.Found -> {
          val contact = ApprovedContact(result.contact.id, ServerContact(address, label).displayLabel)
          KidsSettings.approvedContacts = KidsSettings.approvedContacts.filter { it.id != contact.id } + contact
          resolved[address] = contact.id.serialize()
          pending.remove(address)
        }
        // Tried again the next time the parent saves the Messenger page.
        KidsApprovedContacts.LookupResult.NotFound, KidsApprovedContacts.LookupResult.InvalidNumber -> {
          Log.w(TAG, "No Signal account for an approved contact from the server ($result)")
          pending.remove(address)
        }
        // Tried again at the next start or when the main screen opens.
        KidsApprovedContacts.LookupResult.NetworkError -> break
      }
    }
    writeMap(SERVER_CONTACTS, resolved)
    writeMap(PENDING_CONTACTS, pending)
  }

  private fun readMap(key: String): MutableMap<String, String> {
    return prefs.getStringSet(key, emptySet()).orEmpty()
      .associate { it.substringBefore('|') to it.substringAfter('|') }
      .toMutableMap()
  }

  private fun writeMap(key: String, map: Map<String, String>) {
    prefs.edit { putStringSet(key, map.map { (k, v) -> "$k|$v" }.toSet()) }
  }
}
