package dev.hermes.android.phone

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The system contact picker a Contacts-off Hermes lookup waits on (row 259). One pick at a time: [pick] opens the picker
 * activity and suspends until the owner picks one contact, cancels, or the waiting request's deadline cancels the wait.
 * The picker's own temporary grant covers the picked contact only, so no address book is read and READ_CONTACTS is never needed.
 */
internal object PhoneContactPicker : ContactPicker {
    private lateinit var app: Context
    private val lock = Mutex()
    @Volatile private var pending: CompletableDeferred<PickedContact?>? = null

    fun init(context: Context) { app = context.applicationContext }

    override suspend fun pick(): PickedContact? = lock.withLock {
        val deferred = CompletableDeferred<PickedContact?>()
        pending = deferred
        try {
            app.startActivity(Intent(app, PhoneContactPickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            pending = null
            return@withLock null
        }
        try {
            deferred.await()
        } finally {
            pending = null
        }
    }

    /** The picker activity's answer; a late answer after the wait ended (deadline) is dropped. */
    internal fun complete(picked: PickedContact?) { pending?.complete(picked) }
}

/** Android's picker over phone numbers: its grant covers the one picked row, so no contacts permission is needed. */
internal fun pickPhoneNumberIntent(): Intent = Intent(Intent.ACTION_PICK).setType(ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE)

/** The picked row only, under the grant the picker issued for it: display name and number, nothing else. */
internal fun readPickedContact(resolver: ContentResolver, uri: Uri): PickedContact? = runCatching {
    resolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
        ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use { c ->
        if (c.moveToFirst()) PickedContact(c.getString(0).orEmpty().take(100), c.getString(1).orEmpty().take(40)) else null
    }
}.getOrNull()

/**
 * Draws nothing: starts Android's contact picker (ACTION_PICK over phone numbers) and hands the one picked contact's display
 * name and number to [PhoneContactPicker]. Not exported; only Beacon starts it, from a request the owner already allowed.
 */
internal class PhoneContactPickerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreation (process death or a turn while the picker was open) never asks again: the wait ends as a cancel.
        if (savedInstanceState != null) { PhoneContactPicker.complete(null); finish(); return }
        try {
            startActivityForResult(pickPhoneNumberIntent(), REQUEST)
        } catch (_: Exception) {
            PhoneContactPicker.complete(null)
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST && resultCode == RESULT_OK) {
            PhoneContactPicker.complete(data?.data?.let { readPickedContact(contentResolver, it) })
        } else {
            PhoneContactPicker.complete(null)
        }
        finish()
    }

    companion object { private const val REQUEST = 259 }
}
