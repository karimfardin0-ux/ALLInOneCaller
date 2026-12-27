package app.peacemode

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import java.util.Locale
import java.util.concurrent.Executors

internal fun photoKeys(contact: PhoneContact, normalize: (String) -> String): List<String> = buildSet {
    contact.reference?.lookupKey?.takeIf(String::isNotBlank)?.let { add("contact:$it") }
    for (raw in contact.numbers) {
        if (raw.isBlank() || raw.trim().startsWith("-") || raw.any { it == '*' || it == '#' }) continue
        val key = normalize(raw)
        if (key.any(Char::isDigit)) add("phone:$key")
    }
}.toList()

internal fun photoInitials(name: String): String {
    val words = name.trim().split(Regex("\\s+")).mapNotNull { word -> word.firstOrNull(Char::isLetter) }
    if (words.isEmpty() || name == "Unknown caller") return "?"
    return (words.first().toString() + if (words.size > 1) words.last().toString() else "")
        .uppercase(Locale.ROOT).take(2)
}

// A single compressed image can be reached through Android's lookup key and
// each normalized number. Calls need no contacts-provider query to show it.
internal class ContactPhotoStore(context: Context, private val store: PeaceStore) {
    private val identity = PhoneIdentity(context.applicationContext)
    private val cache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val main = Handler(Looper.getMainLooper())
    private val observers = mutableSetOf<() -> Unit>()
    val worker = Executors.newSingleThreadExecutor()

    fun observe(refresh: () -> Unit) { observers.add(refresh) }
    fun detach(refresh: () -> Unit) { observers.remove(refresh) }

    private fun find(db: SQLiteDatabase, keys: List<String>): Long? {
        for (key in keys) {
            db.rawQuery("SELECT photo FROM photo_links WHERE target = ?", arrayOf(key)).use {
                if (it.moveToFirst()) return it.getLong(0)
            }
        }
        return null
    }

    @Synchronized
    fun load(contact: PhoneContact, small: Boolean): Bitmap? {
        val keys = photoKeys(contact, identity::key)
        if (keys.isEmpty()) return null
        val db = store.readableDatabase
        val id = find(db, keys) ?: return null
        val key = "$id:$small"
        cache.get(key)?.let { return it }
        val bytes = db.rawQuery("SELECT image FROM contact_photos WHERE id = ?", arrayOf(id.toString())).use {
            if (!it.moveToFirst()) return null
            it.getBlob(0)
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = if (small) 4 else 1 }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.also { cache.put(key, it) }
    }

    private fun write(block: (SQLiteDatabase) -> Unit) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            block(db)
            db.execSQL("DELETE FROM contact_photos WHERE NOT EXISTS (SELECT 1 FROM photo_links WHERE photo = contact_photos.id)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        cache.evictAll()
        main.post { observers.toList().forEach { it() } }
    }

    @Synchronized
    fun save(contact: PhoneContact, bytes: ByteArray?) {
        val keys = photoKeys(contact, identity::key)
        require(keys.isNotEmpty())
        write { db ->
            val previous = find(db, keys)
            if (bytes == null) {
                if (previous != null) db.delete("photo_links", "photo = ?", arrayOf(previous.toString()))
                return@write
            }
            require(bytes.size in 1..768_000)
            val values = ContentValues().apply { put("image", bytes) }
            val id = if (previous == null) db.insertOrThrow("contact_photos", null, values)
                else {
                    check(db.update("contact_photos", values, "id = ?", arrayOf(previous.toString())) == 1)
                    previous
                }
            for (key in keys) db.execSQL("INSERT OR REPLACE INTO photo_links(target,photo) VALUES (?,?)", arrayOf<Any>(key, id))
        }
    }

    @Synchronized
    fun relink(before: List<String>, after: List<String>) {
        if (before.isEmpty() || before == after) return
        val old = photoKeys(PhoneContact("", before), identity::key)
        val current = photoKeys(PhoneContact("", after), identity::key)
        val id = find(store.readableDatabase, old) ?: return
        write { db ->
            for (key in old - current.toSet()) db.delete("photo_links", "target = ? AND photo = ?", arrayOf(key, id.toString()))
            for (key in current) db.execSQL("INSERT OR IGNORE INTO photo_links(target,photo) VALUES (?,?)", arrayOf<Any>(key, id))
        }
    }

    companion object {
        fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE contact_photos (id INTEGER PRIMARY KEY, image BLOB NOT NULL)")
            db.execSQL("CREATE TABLE photo_links (target TEXT PRIMARY KEY, photo INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX photo_links_photo ON photo_links(photo)")
        }
    }
}

internal class ContactAvatar(
    private val ui: PeaceUi, private val size: Int, private val loaded: ((Boolean) -> Unit)? = null
) : FrameLayout(ui.activity) {
    private val store = PeaceEngine.get(context).store.photos
    private val initials = ui.text("", (size * .38).toInt(), Color.WHITE, true).apply {
        gravity = Gravity.CENTER
        setSingleLine()
    }
    private val picture = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private var person: PhoneContact? = null
    @Volatile private var generation = 0
    private val refresh: () -> Unit = { reload() }

    init {
        layoutParams = LinearLayout.LayoutParams(ui.dp(size), ui.dp(size)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) { outline.setOval(0, 0, view.width, view.height) }
        }
        clipToOutline = true
        addView(initials, LayoutParams(-1, -1))
        addView(picture, LayoutParams(-1, -1))
    }

    fun bind(value: PhoneContact) {
        if (person == value) return
        person = value
        generation++
        picture.setImageDrawable(null)
        initials.visibility = VISIBLE
        initials.text = photoInitials(value.name)
        val tone = (value.name.hashCode() and 0x7fffffff) % 360
        setBackgroundColor(Color.HSVToColor(floatArrayOf(tone.toFloat(), .55f, .52f)))
        if (isAttachedToWindow) reload()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        store.observe(refresh)
        reload()
    }

    override fun onDetachedFromWindow() {
        generation++
        store.detach(refresh)
        super.onDetachedFromWindow()
    }

    private fun reload() {
        val target = person ?: return
        val token = ++generation
        store.worker.execute {
            if (token != generation) return@execute
            val bitmap = platformOr<Bitmap?>("Cannot load the contact photo", null) { store.load(target, size <= 52) }
            if (token != generation) return@execute
            ui.activity.runOnUiThread {
                if (token != generation || !isAttachedToWindow) return@runOnUiThread
                picture.setImageBitmap(bitmap)
                initials.visibility = if (bitmap == null) VISIBLE else GONE
                loaded?.invoke(bitmap != null)
            }
        }
    }
}

internal fun PeaceUi.contactPhotoControl(person: PhoneContact, size: Int = 86): View {
    fun open() = ContactPhotoActivity.open(activity, person)
    val action = button("Add photo") { open() }
    val avatar = ContactAvatar(this, size) { exists ->
        action.text = if (exists) "Change photo" else "Add photo"
    }.apply {
        bind(person)
        onPeaceClick { open() }
    }
    return col().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(avatar)
        addView(space(6))
        addView(action, LinearLayout.LayoutParams(-2, -2))
        addView(space(10))
    }
}
