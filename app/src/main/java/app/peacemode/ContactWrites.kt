package app.peacemode

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.ContactsContract
import android.provider.ContactsContract.AggregationExceptions
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.telephony.PhoneNumberUtils

internal data class ContactAccount(
    val name: String?, val type: String?, val dataSet: String? = null, val androidDefault: Boolean = false
) {
    fun label(local: ContactAccount): String = when {
        androidDefault -> "Android default"
        this == local || name == null -> "Device / Phone"
        type == "com.google" -> "Google · $name"
        else -> listOfNotNull(name, type, dataSet).joinToString(" · ")
    }
}

internal data class ContactAccounts(val local: ContactAccount, val choices: List<ContactAccount>)
internal data class ContactSource(val id: Long, val version: Long, val name: String)
internal data class ContactRemoval(
    val reference: ContactReference, val name: String, val numbers: List<String>,
    val sources: List<ContactSource>, val writable: List<ContactSource>
) {
    val hasReadOnly get() = sources.size > writable.size
}

internal fun validateContactRemoval(
    selected: ContactReference, current: ContactRemoval, selectedNumber: String, normalize: (String) -> String
): ContactRemoval {
    val key = normalize(selectedNumber)
    if (selected.id <= 0 || selected.lookupKey.isNullOrBlank() || current.reference != selected ||
        key.isBlank() || current.numbers.none { normalize(it) == key }) {
        throw ContactEditException("This contact has changed. Reopen it and try again.")
    }
    if (current.writable.isEmpty()) throw ContactEditException("This contact is read-only. Manage it in its original account.")
    if (!current.sources.containsAll(current.writable)) throw ContactEditException("Contact changed. Please reopen it.")
    return current
}
internal data class ContactField(
    val id: Long, val rawId: Long, val version: Long, val value: String, val writable: Boolean
)
internal data class EditablePhone(val field: ContactField, val type: Int, val label: String?)
internal data class ContactTag(val label: String, val type: Int = Relation.TYPE_CUSTOM) {
    companion object {
        val presets = listOf(ContactTag("Mom", Relation.TYPE_MOTHER), ContactTag("Dad", Relation.TYPE_FATHER),
            ContactTag("Sister", Relation.TYPE_SISTER), ContactTag("Brother", Relation.TYPE_BROTHER),
            ContactTag("Partner", Relation.TYPE_PARTNER), ContactTag("Friend", Relation.TYPE_FRIEND),
            ContactTag("Work"), ContactTag("Doctor"), ContactTag("Emergency"))
    }
}
internal data class EditableRelation(val field: ContactField, val tag: ContactTag)
internal data class ContactTagChange(val tag: ContactTag?)
internal data class EditableContact(
    val id: Long, val name: String, val writableSources: Map<Long, ContactSource>,
    val insertSource: ContactSource?, val nameField: ContactField?, val phones: List<EditablePhone>,
    val linkTarget: ContactSource?, val relation: EditableRelation?
) {
    val needsEditableEntry get() = linkTarget != null
}

internal data class ContactNumberDraft(val original: EditablePhone?, val text: String)
internal data class ContactChange(
    val displayName: String, val numbers: List<String>, val tagChange: ContactTagChange? = null,
    val originalNumbers: List<String> = emptyList()
)
internal class ContactEditException(message: String) : IllegalStateException(message)

internal class ContactWrites(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val identity = PhoneIdentity(context)

    fun localAccount(): ContactAccount = if (Build.VERSION.SDK_INT >= 30) {
        platformOr("Cannot read the device contacts account", ContactAccount(null, null)) {
            ContactAccount(RawContacts.getLocalAccountName(context), RawContacts.getLocalAccountType(context))
        }
    } else ContactAccount(null, null)

    fun availableAccounts(): ContactAccounts {
        val local = localAccount()
        val default = preferredAccount(local)
        val contactAdapters = platformOr("Cannot list Contacts sync adapters", emptyList()) {
            ContentResolver.getSyncAdapterTypes().filter { it.authority == ContactsContract.AUTHORITY }
        }
        val uploading = contactAdapters.filter { it.supportsUploading() }.map { it.accountType }.toSet()
        val listed = linkedSetOf<ContactAccount>()
        if (default != null) listed.add(default)
        // Android 16 can restrict new device-only contacts when its default is a cloud account.
        if (Build.VERSION.SDK_INT < 36 || default == null || default == local) {
            if (Build.VERSION.SDK_INT >= 36 && default == null && local.name == null) {
                listed.add(ContactAccount(null, null, androidDefault = true))
            } else listed.add(local)
        }
        platformOr("Cannot read Contacts provider accounts", Unit) {
            val columns = arrayOf(RawContacts.ACCOUNT_NAME, RawContacts.ACCOUNT_TYPE, RawContacts.DATA_SET)
            resolver.query(RawContacts.CONTENT_URI, columns,
                "${RawContacts.DELETED} = 0 AND ${RawContacts.RAW_CONTACT_IS_READ_ONLY} = 0 AND ${RawContacts.ACCOUNT_NAME} IS NOT NULL",
                null, null)?.use { rows ->
                while (rows.moveToNext()) {
                    val account = ContactAccount(rows.getString(0), rows.getString(1), rows.getString(2))
                    if (account.type in uploading) listed.add(account)
                }
            }
        }
        platformOr("Cannot read visible Contacts accounts", Unit) {
            AccountManager.get(context).accounts.filter { it.type in uploading }.forEach {
                listed.add(ContactAccount(it.name, it.type))
            }
        }
        platformOr("Cannot read Contacts account preferences", Unit) {
            val settings = ContactsContract.Settings.CONTENT_URI
            val columns = arrayOf(ContactsContract.Settings.ACCOUNT_NAME, ContactsContract.Settings.ACCOUNT_TYPE,
                ContactsContract.Settings.DATA_SET)
            resolver.query(settings, columns, null, null, null)?.use { rows ->
                while (rows.moveToNext()) {
                    val account = ContactAccount(rows.getString(0), rows.getString(1), rows.getString(2))
                    if (account.name != null && account.type in uploading) listed.add(account)
                }
            }
        }
        return ContactAccounts(local, listed.toList().ifEmpty { listOf(local) })
    }

    @Suppress("DEPRECATION")
    private fun preferredAccount(local: ContactAccount): ContactAccount? {
        return when {
            // The project compiles against API 35. This is the public API-36 replacement, when present.
            Build.VERSION.SDK_INT >= 36 -> runCatching {
                val defaults = Class.forName("android.provider.ContactsContract\$RawContacts\$DefaultAccount")
                val current = defaults.getMethod("getDefaultAccountForNewContacts", ContentResolver::class.java)
                    .invoke(null, resolver) ?: return@runCatching null
                val state = current.javaClass.getMethod("getState").invoke(current)
                when (state) {
                    current.javaClass.getField("DEFAULT_ACCOUNT_STATE_CLOUD").getInt(null) ->
                        (current.javaClass.getMethod("getAccount").invoke(current) as? Account)?.let {
                            ContactAccount(it.name, it.type)
                        }
                    current.javaClass.getField("DEFAULT_ACCOUNT_STATE_LOCAL").getInt(null),
                    current.javaClass.getField("DEFAULT_ACCOUNT_STATE_NOT_SET").getInt(null) -> local
                    else -> null
                }
            }.getOrNull()
            Build.VERSION.SDK_INT >= 33 -> platformOr("Cannot read Android’s default contacts account", null) {
                ContactsContract.Settings.getDefaultAccount(resolver)?.let { ContactAccount(it.name, it.type) }
            }
            else -> null
        }
    }

    fun create(name: String, phone: String, account: ContactAccount, tag: ContactTag? = null): ContactChange {
        val operations = arrayListOf(
            insertRaw(account),
            nameRow(name).withValueBackReference(Data.RAW_CONTACT_ID, 0).build(),
            newPhone(phone).withValueBackReference(Data.RAW_CONTACT_ID, 0).build()
        )
        if (tag != null) operations.add(relationRow(tag).withValueBackReference(Data.RAW_CONTACT_ID, 0).build())
        resolver.applyBatch(ContactsContract.AUTHORITY, operations)
        return ContactChange(name, listOf(phone), tag?.let(::ContactTagChange))
    }

    private fun insertRaw(account: ContactAccount): ContentProviderOperation {
        val raw = ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
        if (!account.androidDefault) {
            raw.withValue(RawContacts.ACCOUNT_NAME, account.name)
                .withValue(RawContacts.ACCOUNT_TYPE, account.type)
                .withValue(RawContacts.DATA_SET, account.dataSet)
        }
        return raw.build()
    }

    fun read(reference: ContactReference): EditableContact {
        val lookupUri = reference.lookupKey?.let { Contacts.getLookupUri(reference.id, it) }
        val uri = if (lookupUri == null) ContentUris.withAppendedId(Contacts.CONTENT_URI, reference.id)
            else Contacts.lookupContact(resolver, lookupUri) ?: throw ContactEditException("This contact is no longer available.")
        val header = resolver.query(uri, arrayOf(Contacts._ID, Contacts.DISPLAY_NAME_PRIMARY),
            null, null, null)?.use { rows ->
            if (!rows.moveToFirst()) null else rows.getLong(0) to rows.getString(1).orEmpty()
        } ?: throw ContactEditException("This contact is no longer available.")
        val (id, name) = header
        val writable = readSources(id, writableOnly = true)
        val linkTarget = if (writable.isEmpty()) {
            val original = readSources(id, writableOnly = false).values
            original.firstOrNull { it.name == name } ?: original.firstOrNull()
                ?: throw ContactEditException("This contact no longer has a source to edit or link.")
        } else null
        val names = linkedMapOf<Long, ContactField>()
        val phones = mutableListOf<EditablePhone>()
        val relations = mutableListOf<EditableRelation>()
        val projection = arrayOf(Data._ID, Data.RAW_CONTACT_ID, Data.DATA_VERSION, Data.MIMETYPE,
            Data.DATA1, Data.DATA2, Data.DATA3)
        val selection = "${Data.CONTACT_ID} = ? AND ${Data.MIMETYPE} IN (?,?,?)"
        val args = arrayOf(id.toString(), Phone.CONTENT_ITEM_TYPE, StructuredName.CONTENT_ITEM_TYPE, Relation.CONTENT_ITEM_TYPE)
        // The provider supports these read-only flags as filters, but omits them from public query projections.
        val editableRows: Set<Long> = if (writable.isEmpty()) emptySet() else {
            resolver.query(Data.CONTENT_URI, arrayOf(Data._ID), "$selection AND ${Data.IS_READ_ONLY} = 0",
                args, null)?.use { rows -> buildSet { while (rows.moveToNext()) add(rows.getLong(0)) } }
                ?: throw ContactEditException("Android could not check which contact fields are editable.")
        }
        val rows = resolver.query(Data.CONTENT_URI, projection, selection, args, "${Data.IS_SUPER_PRIMARY} DESC, ${Data.IS_PRIMARY} DESC, ${Data._ID}")
            ?: throw ContactEditException("Android could not read this contact.")
        rows.use {
            while (it.moveToNext()) {
                val fieldId = it.getLong(0)
                val rawId = it.getLong(1)
                val field = ContactField(fieldId, rawId, it.getLong(2), it.getString(4).orEmpty(),
                    rawId in writable && fieldId in editableRows)
                when (it.getString(3)) {
                    Phone.CONTENT_ITEM_TYPE -> phones.add(EditablePhone(field, it.getInt(5), it.getString(6)))
                    Relation.CONTENT_ITEM_TYPE -> {
                        val type = it.getInt(5)
                        val label = it.getString(6)
                        val tag = ContactTag.presets.firstOrNull { preset ->
                            preset.type == type && (type != Relation.TYPE_CUSTOM || preset.label == label)
                        } ?: ContactTag(label?.takeIf(String::isNotBlank)
                            ?: field.value.takeIf { type == Relation.TYPE_CUSTOM && it.isNotBlank() }
                            ?: Relation.getTypeLabel(context.resources, type, null).toString(), type)
                        relations.add(EditableRelation(field, tag))
                    }
                    StructuredName.CONTENT_ITEM_TYPE -> if (field.writable) names.putIfAbsent(rawId, field)
                }
            }
        }
        val source = writable.values.firstOrNull { it.name == name }
            ?: writable.values.firstOrNull { it.id in names } ?: writable.values.firstOrNull()
        val nameField = names[source?.id]
        val editableName = nameField?.value?.ifBlank { name } ?: name
        val relation = relations.firstOrNull { it.field.writable && it.field.rawId == source?.id }
            ?: relations.firstOrNull { it.field.writable } ?: relations.firstOrNull()
        return EditableContact(id, editableName, writable, source, nameField, phones, linkTarget, relation)
    }

    private fun readSources(id: Long, writableOnly: Boolean): Map<Long, ContactSource> {
        val columns = arrayOf(RawContacts._ID, RawContacts.VERSION, RawContacts.DISPLAY_NAME_PRIMARY)
        val selection = if (writableOnly) WRITABLE_SOURCES else ACTIVE_SOURCES
        val rows = resolver.query(RawContacts.CONTENT_URI, columns, selection, arrayOf(id.toString()), RawContacts._ID)
            ?: throw ContactEditException("Android could not read this contact’s accounts.")
        return rows.use {
            buildMap {
                while (it.moveToNext()) {
                    val item = ContactSource(it.getLong(0), it.getLong(1), it.getString(2).orEmpty())
                    put(item.id, item)
                }
            }
        }
    }

    // Never delete by phone number. Pin the selected contact and every source version
    // before displaying the confirmation, then assert them in the same batch as deletion.
    fun previewRemoval(reference: ContactReference, number: String): ContactRemoval {
        val id = reference.id
        val sources = readSources(id, writableOnly = false).values.toList()
        val writable = readSources(id, writableOnly = true).values.toList()
        val projection = arrayOf(Phone.CONTACT_ID, Phone.LOOKUP_KEY, Phone.DISPLAY_NAME, Phone.NUMBER)
        val snapshot = resolver.query(Phone.CONTENT_URI, projection, "${Phone.CONTACT_ID} = ?",
            arrayOf(id.toString()), Phone._ID)?.use { rows ->
            if (!rows.moveToFirst()) return@use null
            val ref = ContactReference(rows.getLong(0), rows.getString(1))
            val name = rows.getString(2).orEmpty().ifBlank { number }
            val numbers = linkedSetOf<String>()
            do {
                rows.getString(3)?.takeIf(String::isNotBlank)?.let(numbers::add)
            } while (rows.moveToNext())
            ContactRemoval(ref, name, numbers.toList(), sources, writable)
        } ?: throw ContactEditException("This contact is no longer available.")
        return validateContactRemoval(reference, snapshot, number, identity::key)
    }

    fun remove(snapshot: ContactRemoval) {
        val id = snapshot.reference.id
        val args = arrayOf(id.toString())
        val expected = snapshot.writable.size
        require(expected > 0 && id > 0)
        val batch = arrayListOf(
            ContentProviderOperation.newAssertQuery(Contacts.CONTENT_URI)
                .withSelection("${Contacts._ID} = ? AND ${Contacts.LOOKUP_KEY} = ?",
                    arrayOf(id.toString(), requireNotNull(snapshot.reference.lookupKey)))
                .withExpectedCount(1).build(),
            ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI)
                .withSelection(ACTIVE_SOURCES, args).withExpectedCount(snapshot.sources.size).build()
        )
        for (source in snapshot.sources) {
            batch.add(assertSource(source, id, writable = source in snapshot.writable))
        }
        batch.add(ContentProviderOperation.newDelete(RawContacts.CONTENT_URI)
            .withSelection(WRITABLE_SOURCES, args).withExpectedCount(expected).build())
        resolver.applyBatch(ContactsContract.AUTHORITY, batch)
    }

    fun append(reference: ContactReference, number: String): ContactChange {
        val contact = read(reference)
        val source = contact.insertSource ?: throw ContactEditException("This contact is read-only.")
        val existing = contact.phones.map { it.field.value }
        if (existing.any { numberKey(it) == numberKey(number) }) {
            throw ContactEditException("This number is already saved for this contact.")
        }
        resolver.applyBatch(ContactsContract.AUTHORITY, arrayListOf(assertSource(source, contact.id, writable = true),
            newPhone(number).withValue(Data.RAW_CONTACT_ID, source.id).build()))
        return ContactChange(contact.name, existing + number, originalNumbers = existing)
    }

    fun edit(
        contact: EditableContact, name: String, draft: List<ContactNumberDraft>, tagChange: ContactTagChange? = null
    ): ContactChange {
        val list = draft.map { it.text }
        val originalNumbers = contact.phones.map { it.field.value }
        val circleTag = tagChange ?: contact.relation?.tag?.let(::ContactTagChange)
        val originalCounts = contact.phones.groupingBy { numberKey(it.field.value) }.eachCount()
        if (list.groupingBy(::numberKey).eachCount().any { (key, count) -> count > 1 && count > (originalCounts[key] ?: 0) }) {
            throw ContactEditException("That number is already in this contact.")
        }
        val linkTarget = contact.linkTarget
        if (linkTarget != null) {
            val tag = if (tagChange == null) contact.relation?.tag else tagChange.tag
            return linkEditableEntry(contact.id, linkTarget, name, draft, tag)
                .copy(tagChange = circleTag, originalNumbers = originalNumbers)
        }
        val insertSource = requireNotNull(contact.insertSource)
        val changes = arrayListOf<ContentProviderOperation>()
        val sources = linkedSetOf<ContactSource>()

        if (name != contact.name) {
            sources.add(insertSource)
            val field = contact.nameField
            if (field == null) changes.add(nameRow(name).withValue(Data.RAW_CONTACT_ID, insertSource.id).build())
            else changes.add(changeField(ContentProviderOperation.newUpdate(Data.CONTENT_URI), field)
                .withValue(StructuredName.DISPLAY_NAME, name).build())
        }

        val edited = draft.mapNotNull { phone -> phone.original?.field?.id?.let { it to phone.text } }.toMap()
        for (phone in contact.phones) {
            val field = phone.field
            val text = edited[field.id]
            if (text == field.value) continue
            if (!field.writable) throw ContactEditException("A selected number is read-only.")
            sources.add(contact.writableSources.getValue(field.rawId))
            val op = if (text == null) changeField(ContentProviderOperation.newDelete(Data.CONTENT_URI), field)
                else changeField(ContentProviderOperation.newUpdate(Data.CONTENT_URI), field)
                    .withValue(Phone.NUMBER, text)
                    .withValue(Phone.NORMALIZED_NUMBER, identity.key(text).takeIf { it.startsWith("+") })
            changes.add(op.build())
        }
        for (entry in draft.filter { it.original == null }) {
            sources.add(insertSource)
            changes.add(newPhone(entry.text).withValue(Data.RAW_CONTACT_ID, insertSource.id).build())
        }
        if (tagChange != null) {
            val field = contact.relation?.field?.takeIf { it.writable }
            val tag = tagChange.tag
            if (field != null) {
                sources.add(contact.writableSources.getValue(field.rawId))
                val operation = if (tag == null) changeField(ContentProviderOperation.newDelete(Data.CONTENT_URI), field)
                else changeField(ContentProviderOperation.newUpdate(Data.CONTENT_URI), field).withTag(tag)
                changes.add(operation.build())
            } else if (tag != null) {
                sources.add(insertSource)
                changes.add(relationRow(tag).withValue(Data.RAW_CONTACT_ID, insertSource.id).build())
            }
        }
        if (changes.isNotEmpty()) {
            val batch = ArrayList(sources.map { assertSource(it, contact.id, writable = true) })
            batch.addAll(changes)
            resolver.applyBatch(ContactsContract.AUTHORITY, batch)
        }
        return ContactChange(name, list, circleTag, originalNumbers)
    }

    private fun linkEditableEntry(
        contactId: Long, target: ContactSource, name: String, draft: List<ContactNumberDraft>, tag: ContactTag? = null
    ): ContactChange {
        val accounts = availableAccounts()
        val account = accounts.choices.firstOrNull { it == accounts.local || it.androidDefault || it.type == "com.google" }
            ?: ContactAccount(null, null, androidDefault = true)
        val batch = arrayListOf(
            assertSource(target, contactId, writable = false),
            ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI)
                .withSelection(WRITABLE_SOURCES, arrayOf(contactId.toString())).withExpectedCount(0).build()
        )
        val rawIndex = batch.size
        batch.add(insertRaw(account))
        batch.add(nameRow(name).withValueBackReference(Data.RAW_CONTACT_ID, rawIndex).build())
        val numbers = draft.distinctBy { numberKey(it.text) }
        numbers.forEach {
            batch.add(newPhone(it.text, it.original?.type ?: Phone.TYPE_MOBILE, it.original?.label)
                .withValueBackReference(Data.RAW_CONTACT_ID, rawIndex).build())
        }
        if (tag != null) batch.add(relationRow(tag).withValueBackReference(Data.RAW_CONTACT_ID, rawIndex).build())
        batch.add(ContentProviderOperation.newUpdate(AggregationExceptions.CONTENT_URI)
            .withValue(AggregationExceptions.TYPE, AggregationExceptions.TYPE_KEEP_TOGETHER)
            .withValue(AggregationExceptions.RAW_CONTACT_ID1, target.id)
            .withValueBackReference(AggregationExceptions.RAW_CONTACT_ID2, rawIndex)
            .withExpectedCount(1).build())
        resolver.applyBatch(ContactsContract.AUTHORITY, batch)
        return ContactChange(name, numbers.map { it.text })
    }

    private fun numberKey(value: String) = identity.key(value) + PhoneNumberUtils.extractPostDialPortion(value).orEmpty()

    private fun nameRow(name: String) = ContentProviderOperation.newInsert(Data.CONTENT_URI)
        .withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, name)

    private fun relationRow(tag: ContactTag) = ContentProviderOperation.newInsert(Data.CONTENT_URI)
        .withValue(Data.MIMETYPE, Relation.CONTENT_ITEM_TYPE).withTag(tag)

    private fun ContentProviderOperation.Builder.withTag(tag: ContactTag) = this
        .withValue(Relation.NAME, tag.label).withValue(Relation.TYPE, tag.type)
        .withValue(Relation.LABEL, tag.label.takeIf { tag.type == Relation.TYPE_CUSTOM })

    private fun newPhone(phone: String, type: Int = Phone.TYPE_MOBILE, label: String? = null) =
        ContentProviderOperation.newInsert(Data.CONTENT_URI)
        .withValue(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, phone)
        .withValue(Phone.TYPE, type).apply { if (label != null) withValue(Phone.LABEL, label) }

    private fun assertSource(source: ContactSource, contactId: Long, writable: Boolean): ContentProviderOperation {
        val selection = if (writable) WRITABLE_SOURCES else ACTIVE_SOURCES
        return ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI)
            .withSelection("$selection AND ${RawContacts._ID} = ?", arrayOf(contactId.toString(), source.id.toString()))
            .withValue(RawContacts.VERSION, source.version).withExpectedCount(1).build()
    }

    private fun changeField(op: ContentProviderOperation.Builder, field: ContactField) = op
        .withSelection("${Data._ID} = ? AND ${Data.RAW_CONTACT_ID} = ? AND ${Data.IS_READ_ONLY} = 0 AND ${Data.DATA_VERSION} = ?",
            arrayOf(field.id.toString(), field.rawId.toString(), field.version.toString())).withExpectedCount(1)

    private companion object {
        const val ACTIVE_SOURCES = "${RawContacts.CONTACT_ID} = ? AND ${RawContacts.DELETED} = 0"
        const val WRITABLE_SOURCES = "$ACTIVE_SOURCES AND ${RawContacts.RAW_CONTACT_IS_READ_ONLY} = 0"
    }
}
