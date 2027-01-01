package com.annhonii.revault

import android.app.AppOpsManager
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Process
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.Settings
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream

/** Each category is backed up on its own; all but media are JSON arrays. */
class PhoneData(private val context: Context) {
    private val resolver = context.contentResolver
    private val wifi = context.getSystemService(WifiManager::class.java)!!

    private val smsColumns = arrayOf("address", "body", "date", "date_sent", "type", "read")
    private val callColumns = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE,
        CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.NEW)

    /** Writes one category and returns a line for the log. */
    fun write(category: Category, out: OutputStream): String {
        if (category == Category.MEDIA) {
            val (saved, unreadable) = Media(context).write(out)
            return "Saved $saved media files" + if (unreadable > 0) ", $unreadable unreadable" else ""
        }
        val items = when (category) {
            Category.WIFI -> exportWifi()
            Category.MESSAGES -> rows(Telephony.Sms.CONTENT_URI, smsColumns)
            Category.CALLS -> rows(CallLog.Calls.CONTENT_URI, callColumns)
            Category.CONTACTS -> exportContacts()
            Category.SETTINGS -> exportSettings()
            Category.QS_TILES -> exportTiles()
            Category.MEDIA -> error("handled above")
        }
        out.write(items.toString().toByteArray())
        return "Saved ${items.length()} from ${category.title}"
    }

    /** Existing entries are skipped. */
    fun read(category: Category, input: InputStream): String {
        if (category == Category.MEDIA) {
            val (added, failed) = Media(context).read(input)
            check(failed == 0) { "$added restored, $failed could not be restored" }
            return "Restored $added media files"
        }
        val items = JSONArray(input.readBytes().decodeToString())
        val count = when (category) {
            Category.WIFI -> restoreWifi(items)
            Category.CALLS -> insertMissing(CallLog.Calls.CONTENT_URI, items,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE))
            Category.CONTACTS -> restoreContacts(items)
            Category.SETTINGS -> restoreSettings(items)
            Category.QS_TILES -> restoreTiles(items)
            Category.MESSAGES -> {
                // Only the default SMS app may write SMS; grant the app-op just for this step.
                setSmsWrite(AppOpsManager.MODE_ALLOWED)
                try {
                    insertMissing(Telephony.Sms.CONTENT_URI, items, arrayOf("address", "date", "body"))
                } finally {
                    setSmsWrite(AppOpsManager.MODE_DEFAULT)
                }
            }
            Category.MEDIA -> error("handled above")
        }
        val note = if (category == Category.QS_TILES) ". Reboot now to apply tile sizes" else ""
        return "Restored $count to ${category.title}$note"
    }

    /** Tile order plus the related brightness slider and auto-add settings. */
    private fun exportTiles(): JSONArray {
        val out = JSONArray()
        for (key in qsKeys) {
            val value = Settings.Secure.getString(resolver, key) ?: continue
            out.put(JSONObject().put("key", key).put("value", value))
        }
        check(!Settings.Secure.getString(resolver, TILES_KEY).isNullOrEmpty()) {
            "No saved tile layout. Edit your Quick Settings once, then retry."
        }
        // Large/small tile sizes; absent on ROMs whose SystemUI has no such file.
        runCatching { AppData(context).readTileSizes() }.getOrNull()?.let { xml ->
            for (name in TileSizes.names) {
                val element = TileSizes.extract(xml, name) ?: continue
                out.put(JSONObject().put("key", name).put("value", element))
            }
        }
        return out
    }

    private fun restoreTiles(items: JSONArray): Int {
        val values = (0 until items.length()).map { items.getJSONObject(it) }
            .associate { it.getString("key") to it.getString("value") }
        check(TILES_KEY in values) { "Backup has no tiles" }
        // Order of qsKeys matters: auto-added tiles are recorded before the list is replaced.
        val count = qsKeys.count { key ->
            val value = values[key]
            value != null && Settings.Secure.putString(resolver, key, value)
        }
        val sizes = values.filterKeys { it in TileSizes.names }
        if (sizes.isEmpty()) return count
        val apps = AppData(context)
        val current = runCatching { apps.readTileSizes() }.getOrDefault("<map>\n</map>\n")
        apps.writeTileSizes(TileSizes.merge(current, sizes))
        return count + sizes.size
    }

    // Only settings that are safe to carry between ROMs.
    private val TILES_KEY = "sysui_qs_tiles"
    private val qsKeys = listOf("qs_auto_tiles", "qs_brightness_slider_position",
        "qs_show_auto_brightness", "qs_show_brightness_slider", TILES_KEY)

    private val settingKeys = mapOf(
        "system" to listOf("screen_off_timeout", "screen_brightness_mode", "font_scale",
            "haptic_feedback_enabled", "accelerometer_rotation", "time_12_24", "sound_effects_enabled",
            "vibrate_when_ringing", "show_password", "dtmf_tone"),
        "secure" to listOf("ui_night_mode", "long_press_timeout", "show_ime_with_hard_keyboard",
            "lock_screen_show_notifications", "lock_screen_allow_private_notifications",
            "night_display_auto_mode", "night_display_activated", "doze_enabled", "screensaver_enabled"),
        "global" to listOf("window_animation_scale", "transition_animation_scale",
            "animator_duration_scale", "auto_time", "auto_time_zone", "stay_on_while_plugged_in"),
    )

    private fun exportSettings(): JSONArray {
        val out = JSONArray()
        for ((table, keys) in settingKeys) for (key in keys) {
            val value = runCatching {
                when (table) {
                    "system" -> Settings.System.getString(resolver, key)
                    "secure" -> Settings.Secure.getString(resolver, key)
                    else -> Settings.Global.getString(resolver, key)
                }
            }.getOrNull() ?: continue
            out.put(JSONObject().put("table", table).put("key", key).put("value", value))
        }
        return out
    }

    private fun restoreSettings(items: JSONArray): Int {
        var count = 0
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val table = item.getString("table")
            val key = item.getString("key")
            if (settingKeys[table]?.contains(key) != true) continue
            val value = item.getString("value")
            val done = runCatching {
                when (table) {
                    "system" -> Settings.System.putString(resolver, key, value)
                    "secure" -> Settings.Secure.putString(resolver, key, value)
                    else -> Settings.Global.putString(resolver, key, value)
                }
            }.getOrDefault(false)
            if (done) count++
        }
        return count
    }

    private fun setSmsWrite(mode: Int) {
        context.getSystemService(AppOpsManager::class.java)!!
            .setMode("android:write_sms", Process.myUid(), context.packageName, mode)
    }

    private fun rows(uri: Uri, columns: Array<String>): JSONArray {
        val out = JSONArray()
        val cursor = resolver.query(uri, columns, null, null, null) ?: error("Cannot read $uri")
        cursor.use { c ->
            while (c.moveToNext()) {
                val row = JSONObject()
                columns.forEachIndexed { i, name -> if (!c.isNull(i)) row.put(name, c.getString(i)) }
                out.put(row)
            }
        }
        return out
    }

    private fun insertMissing(uri: Uri, items: JSONArray, identity: Array<String>): Int {
        var added = 0
        for (i in 0 until items.length()) {
            val row = items.getJSONObject(i)
            val where = identity.joinToString(" AND ") { "IFNULL($it,'')=?" }
            val args = identity.map { row.optString(it) }.toTypedArray()
            val exists = resolver.query(uri, arrayOf("_id"), where, args, null)?.use { it.count > 0 }
            if (exists == true) continue
            val values = ContentValues()
            row.keys().forEach { values.put(it, row.getString(it)) }
            if (resolver.insert(uri, values) != null) added++
        }
        return added
    }

    private fun exportWifi(): JSONArray {
        val out = JSONArray()
        for (c in wifi.privilegedConfiguredNetworks) {
            val type = when {
                c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) -> "psk"
                c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.SAE) -> "sae"
                c.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE) && c.wepKeys[0] == null -> "open"
                else -> continue // enterprise and WEP are not supported
            }
            out.put(JSONObject().put("ssid", c.SSID).put("type", type)
                .put("password", c.preSharedKey ?: "").put("hidden", c.hiddenSSID))
        }
        return out
    }

    private fun restoreWifi(items: JSONArray): Int {
        var added = 0
        for (i in 0 until items.length()) {
            val n = items.getJSONObject(i)
            val config = WifiConfiguration()
            config.SSID = n.getString("ssid")
            config.hiddenSSID = n.getBoolean("hidden")
            config.setSecurityParams(when (n.getString("type")) {
                "psk" -> WifiConfiguration.SECURITY_TYPE_PSK
                "sae" -> WifiConfiguration.SECURITY_TYPE_SAE
                else -> WifiConfiguration.SECURITY_TYPE_OPEN
            })
            val password = n.getString("password")
            if (password.isNotEmpty()) config.preSharedKey = password
            val id = wifi.addNetwork(config)
            if (id >= 0) {
                wifi.enableNetwork(id, false)
                added++
            }
        }
        return added
    }

    private fun exportContacts(): JSONArray {
        val byId = LinkedHashMap<Long, JSONObject>()
        val columns = arrayOf(ContactsContract.Data.CONTACT_ID, ContactsContract.Data.MIMETYPE,
            ContactsContract.Data.DATA1)
        val cursor = resolver.query(ContactsContract.Data.CONTENT_URI, columns, null, null, null)
            ?: error("Cannot read contacts")
        cursor.use { c ->
            while (c.moveToNext()) {
                val value = c.getString(2) ?: continue
                val field = when (c.getString(1)) {
                    StructuredName.CONTENT_ITEM_TYPE -> "name"
                    Phone.CONTENT_ITEM_TYPE -> "phones"
                    Email.CONTENT_ITEM_TYPE -> "emails"
                    else -> continue
                }
                val item = byId.getOrPut(c.getLong(0)) {
                    JSONObject().put("name", "").put("phones", JSONArray()).put("emails", JSONArray())
                }
                if (field == "name") item.put(field, value) else item.getJSONArray(field).put(value)
            }
        }
        return JSONArray(byId.values.toList())
    }

    private fun restoreContacts(items: JSONArray): Int {
        val existing = exportContacts().let { a -> (0 until a.length()).map { a.getJSONObject(it).toString() } }.toHashSet()
        var added = 0
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (item.toString() in existing) continue
            val ops = arrayListOf(ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build())
            fun data(mime: String, value: String, type: Int?) {
                val b = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, mime)
                    .withValue(ContactsContract.Data.DATA1, value)
                if (type != null) b.withValue(ContactsContract.Data.DATA2, type)
                ops.add(b.build())
            }
            data(StructuredName.CONTENT_ITEM_TYPE, item.getString("name"), null)
            val phones = item.getJSONArray("phones")
            for (j in 0 until phones.length()) data(Phone.CONTENT_ITEM_TYPE, phones.getString(j), Phone.TYPE_MOBILE)
            val emails = item.getJSONArray("emails")
            for (j in 0 until emails.length()) data(Email.CONTENT_ITEM_TYPE, emails.getString(j), Email.TYPE_HOME)
            resolver.applyBatch(ContactsContract.AUTHORITY, ops)
            added++
        }
        return added
    }
}
