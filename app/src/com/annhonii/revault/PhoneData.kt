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
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject

/** Wi-Fi, SMS, call log and contacts, each backed up on its own as a JSON array. */
class PhoneData(private val context: Context) {
    private val resolver = context.contentResolver
    private val wifi = context.getSystemService(WifiManager::class.java)!!

    private val smsColumns = arrayOf("address", "body", "date", "date_sent", "type", "read")
    private val callColumns = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE,
        CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.NEW)

    fun export(category: Category): JSONArray = when (category) {
        Category.WIFI -> exportWifi()
        Category.MESSAGES -> rows(Telephony.Sms.CONTENT_URI, smsColumns)
        Category.CALLS -> rows(CallLog.Calls.CONTENT_URI, callColumns)
        Category.CONTACTS -> exportContacts()
    }

    /** Returns how many entries were added; existing ones are skipped. */
    fun restore(category: Category, items: JSONArray): Int = when (category) {
        Category.WIFI -> restoreWifi(items)
        Category.CALLS -> insertMissing(CallLog.Calls.CONTENT_URI, items,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE))
        Category.CONTACTS -> restoreContacts(items)
        Category.MESSAGES -> {
            // Only the default SMS app may write SMS; grant the app-op just for this step.
            setSmsWrite(AppOpsManager.MODE_ALLOWED)
            try {
                insertMissing(Telephony.Sms.CONTENT_URI, items, arrayOf("address", "date", "body"))
            } finally {
                setSmsWrite(AppOpsManager.MODE_DEFAULT)
            }
        }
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
