package dev.flutterlauncher.home

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.provider.ContactsContract
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsPickerSessionContract

internal object SelectedContacts {
    data class Selection(private val lookup: Uri, private val name: String?) {
        fun lookup() = lookup
        fun name() = name
    }

    @JvmStatic fun picker(): Intent = if (Build.VERSION.SDK_INT >= 37) {
        Intent(ContactsPickerSessionContract.ACTION_PICK_CONTACTS)
            .putStringArrayListExtra(ContactsPickerSessionContract.EXTRA_PICK_CONTACTS_REQUESTED_DATA_FIELDS,
                arrayListOf(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE))
            .putExtra(ContactsPickerSessionContract.EXTRA_PICK_CONTACTS_SELECTION_LIMIT, 1)
    } else Intent(Intent.ACTION_PICK, Contacts.CONTENT_URI)

    private fun unavailable(): Nothing = throw HostError("unavailable", "选择器没有提供可保存的联系人引用，请重新选择")

    @JvmStatic fun consume(resolver: ContentResolver, uri: Uri, includeName: Boolean): Selection {
        if (uri.scheme != "content") unavailable()
        val path = uri.pathSegments
        if (uri.host == ContactsPickerSessionContract.AUTHORITY && path.size == 2 && path[0] == "sessions") {
            val projection = if (includeName) arrayOf(Data.CONTACT_ID, Data.LOOKUP_KEY, Data.DISPLAY_NAME_PRIMARY)
                else arrayOf(Data.CONTACT_ID, Data.LOOKUP_KEY)
            resolver.query(uri, projection, null, null, null).use { row ->
                if (row == null || !row.moveToFirst()) unavailable()
                val lookup = Contacts.getLookupUri(row.getLong(0), row.getString(1)) ?: unavailable()
                val scoped = uri.userInfo?.let { lookup.buildUpon().encodedAuthority("$it@${ContactsContract.AUTHORITY}").build() } ?: lookup
                return Selection(scoped, if (includeName) row.getString(2) else null)
            }
        }
        if (uri.host != ContactsContract.AUTHORITY || path.size < 2 || path[0] != "contacts") unavailable()
        val lookup = if (path[1] == "lookup") uri else {
            if (path.size != 2 || !path[1].matches(Regex("[0-9]+"))) unavailable()
            Contacts.getLookupUri(resolver, uri)?.buildUpon()?.encodedAuthority(uri.encodedAuthority)?.build() ?: unavailable()
        }
        val name = if (includeName) try {
            resolver.query(uri, arrayOf(Contacts.DISPLAY_NAME_PRIMARY), null, null, null).use {
                if (it != null && it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: SecurityException) { null } else null
        return Selection(lookup, name)
    }

    @JvmStatic fun viewUri(stored: Uri): Uri {
        val user = stored.userInfo ?: return stored
        if (!user.matches(Regex("[0-9]+"))) return stored
        // Android names regular app UIDs u<user>_a<n>. The system UID for user 0 is named simply "system".
        val uid = Process.getUidForName("u${user}_a0")
        return if (uid >= 0 && UserHandle.getUserHandleForUid(uid) == Process.myUserHandle())
            stored.buildUpon().authority(ContactsContract.AUTHORITY).build() else stored
    }
}
