package app.peacemode

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal object MediaRelay {
    private const val JOB_ID = 142410
    private val main = Handler(Looper.getMainLooper())
    private val transfers = Executors.newFixedThreadPool(2)
    private val control = Executors.newSingleThreadExecutor()
    private val syncing = AtomicBoolean()
    private val recovered = AtomicBoolean()
    private val processStarted = System.currentTimeMillis()
    private var lastPrune = 0L
    private val uploading = ConcurrentHashMap<Long, Int>()
    val progressObservers = linkedSetOf<() -> Unit>()
    val settingsObservers = linkedSetOf<() -> Unit>()

    private fun prefs(context: Context) = context.getSharedPreferences("media_delivery", Context.MODE_PRIVATE)
    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", true)
    fun savedOrigin(context: Context): String = prefs(context).getString("origin", "").orEmpty()
    fun savedNumber(context: Context): String = prefs(context).getString("number", "").orEmpty()
    fun usesVerifiedRelay(context: Context): Boolean =
        prefs(context).getBoolean("use_verified_relay", savedOrigin(context).isNotBlank())

    fun chooseVerifiedRelay(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("use_verified_relay", enabled).apply()
        settingsChanged()
    }

    fun transportLabel(context: Context): String = when {
        !usesVerifiedRelay(context) -> "Public link · ${PublicMediaHost.NAME}"
        session(context)?.node == true -> "Custom relay link"
        else -> "Verified relay"
    }

    fun session(context: Context): RelaySession? {
        val all = prefs(context).all
        val origin = all["origin"] as? String ?: return null
        val number = all["number"] as? String ?: return null
        val token = all["token"] as? String ?: return null
        if (all["verified"] == false) return null
        return RelaySession(origin, number, token, node = all["node_api"] == true)
    }

    private fun active(context: Context) = if (enabled(context)) session(context) else null
    private fun current(context: Context, session: RelaySession) = active(context) == session
    private fun api(session: RelaySession) = MediaRelayApi(session.origin, session.token)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("enabled", value).apply()
        schedule(context)
        if (value) sync(context)
        else {
            val app = context.applicationContext
            session(app)?.takeUnless { it.node }?.let { session ->
                control.execute {
                    if (!enabled(app)) quietly { api(session).pause() }
                }
            }
        }
        settingsChanged()
    }

    fun signOut(context: Context) {
        val previous = session(context)
        prefs(context).edit().remove("token").putBoolean("verified", false).putBoolean("use_verified_relay", false).apply()
        schedule(context)
        previous?.takeUnless { it.node }?.let { control.execute { quietly { api(it).signOut() } } }
        settingsChanged()
    }

    fun requestCode(origin: String, number: String, node: Boolean, callback: (String?) -> Unit) = authenticate(callback) {
        if (node) NodeMediaRelay(origin).requestCode(number) else MediaRelayApi(origin).requestCode(number)
    }

    fun verify(context: Context, origin: String, number: String, code: String, node: Boolean, callback: (String?) -> Unit) =
        authenticate(callback) {
            val previous = session(context)
            val verified = if (node) NodeMediaRelay(origin).verifyCode(number, code) else MediaRelayApi(origin).verifyCode(number, code)
            prefs(context).edit().putString("origin", origin).putString("number", number)
                .putString("token", verified.token).putBoolean("verified", true).putBoolean("node_api", verified.node)
                .putBoolean("enabled", true).putBoolean("use_verified_relay", true).apply()
            if (previous != null && !previous.node && previous.endpoint != verified.endpoint) quietly { api(previous).signOut() }
            schedule(context)
            sync(context)
            MediaRecall.resume(context)
            settingsChanged()
        }

    private fun authenticate(callback: (String?) -> Unit, request: () -> Unit) {
        control.execute {
            val error = try {
                request()
                null
            } catch (failure: Exception) {
                mediaFailure(failure)
            }
            main.post { callback(error) }
        }
    }

    fun progress(id: Long?): Int? = id?.let(uploading::get)

    private fun progress(send: MediaSend, value: Int?) {
        if (value == null) uploading.remove(send.id) else uploading[send.id] = value
        main.post { progressObservers.toList().forEach { it() } }
    }

    fun send(
        engine: PeaceEngine, key: String, message: SmsMessage, caption: String, subscription: Int?,
        stillSelectedSim: () -> Int?
    ): Boolean {
        val context = engine.context
        val id = message.localId ?: return false
        val file = message.attachment ?: return false
        val session = active(context)
        val endpoint = if (usesVerifiedRelay(context)) session?.endpoint else PublicMediaHost.ORIGIN
        recover(engine.store.media)
        val send = engine.store.media.begin(id, key, caption, subscription, endpoint) ?: return false
        val usePublic = send.endpoint == PublicMediaHost.ORIGIN
        val useNode = send.endpoint.endsWith("|node")
        CallerSms.changed()
        transfers.execute {
            try {
                if (!enabled(context)) throw RelayProblem("Internet media delivery is off. Turn it on and tap Resend.")
                if (!usePublic) {
                    if (session == null) throw RelayProblem("Verify your number to reconnect to the saved relay.")
                    if (send.endpoint != session.endpoint) throw RelayProblem("Reconnect to the original relay and verified number to resend this attachment.")
                }
                if (usePublic || useNode) {
                    if (!CallerSms.canSendTo(key)) throw RelayProblem("This recipient doesn’t have a valid SMS number.")
                    CallerSms.mediaLinkAccess(context, stillSelectedSim())?.let { throw RelayProblem(it) }
                } else if (!relayNumber.matches(key)) throw RelayProblem("Use the recipient’s number with its country code.")
                fun transportAllowed() = enabled(context) && (usePublic || session != null && current(context, session))
                fun allowed() = transportAllowed() && engine.store.media.active(send)
                val cached = engine.store.media.savedLink(send, System.currentTimeMillis())
                val result = cached ?: run {
                    if (!online(context)) throw RelayProblem("No internet connection. Connect to Wi-Fi or mobile data and tap Resend.")
                    val source = AttachmentFiles.file(context, file)
                    if (!source.isFile || source.length() != file.size) throw RelayProblem("The saved attachment is missing or incomplete.")
                    val report: (Int) -> Unit = { progress(send, it) }
                    progress(send, 0)
                    val reduced = optimizedRelayPhoto(context, file, source)
                    try {
                        if (!allowed()) throw RelayProblem("Internet media delivery stopped.")
                        when {
                            usePublic -> PublicMediaHost.upload(reduced ?: source, file.name, file.mime, ::transportAllowed, report)
                            useNode -> NodeMediaRelay(requireNotNull(session).origin, session.token)
                                .upload(reduced ?: source, file.name, file.mime, ::transportAllowed, report)
                            else -> api(requireNotNull(session)).upload(send.clientId, key, caption, file.name, file.mime,
                                reduced ?: source, ::transportAllowed, report)
                        }
                    } finally {
                        reduced?.delete()
                    }
                }
                if (!engine.store.media.uploaded(send, result)) {
                    if (cached == null) result.deleteToken?.let { token ->
                        quietly {
                            if (usePublic) PublicMediaHost.revoke(result.id, token)
                            else if (useNode) NodeMediaRelay(requireNotNull(session).origin).revoke(result.id, token)
                        }
                    }
                    return@execute
                }
                if (result.route == "LINK") {
                    progress(send, null)
                    CallerSms.changed()
                    val link = requireNotNull(result.link)
                    val body = caption.trim().take(360).ifBlank {
                        if (file.mime.startsWith("image/")) "Photo from PeaceMode" else "Attachment from PeaceMode"
                    }
                    val error = CallerSms.sendMediaLink(engine, send, key, "$body\n$link", stillSelectedSim(), ::allowed)
                    if (error != null) throw RelayProblem(error)
                } else sync(context)
            } catch (failure: Exception) {
                if (session != null && failure is RelayProblem && failure.unauthorized) expire(context, session)
                val text = mediaFailure(failure)
                Log.w("PeaceModeMedia", "Attachment $id · $text")
                platformOr("Cannot save media delivery failure", Unit) { engine.store.media.fail(send, text) }
            } finally {
                progress(send, null)
                CallerSms.changed()
            }
        }
        return true
    }

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        platformOr("Cannot schedule PeaceMode media sync", Unit) {
            if (active(context)?.node != false) scheduler.cancel(JOB_ID)
            else if (scheduler.getPendingJob(JOB_ID) == null) {
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, MediaRelaySyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(15 * MINUTE).setPersisted(true).build()
                scheduler.schedule(job)
            }
        }
    }

    fun recover(context: Context) = recover(PeaceEngine.get(context).store.media)

    private fun recover(store: MediaRelayStore) {
        if (recovered.compareAndSet(false, true)) store.recoverUploads(processStarted)
    }

    fun sync(context: Context, continueSync: () -> Boolean = { true }, finished: () -> Unit = {}): Boolean {
        val app = context.applicationContext
        val session = active(app)?.takeUnless { it.node } ?: return false
        if (!online(app) || !syncing.compareAndSet(false, true)) return false
        control.execute {
            try {
                if (current(app, session) && continueSync()) pull(app, session, continueSync)
            } catch (failure: Exception) {
                if (failure is RelayProblem && failure.unauthorized) expire(app, session)
            } finally {
                syncing.set(false)
                main.post(finished)
            }
        }
        return true
    }

    private fun pull(context: Context, session: RelaySession, continueSync: () -> Boolean) {
        val store = PeaceEngine.get(context).store.media
        val now = System.currentTimeMillis()
        recover(store)
        if (now - lastPrune >= 60 * MINUTE) {
            store.prune(now)
            lastPrune = now
        }
        val ids = store.pendingReceipts(session.endpoint, now)
        val api = api(session)
        val response = api.sync(ids)
        fun allowed() = continueSync() && current(context, session)
        if (!allowed()) return
        val reports = response.getJSONArray("delivered")
        val delivered = buildMap {
            for (index in 0 until reports.length()) {
                val report = reports.getJSONObject(index)
                put(report.getString("id"), report.getLong("timestamp"))
            }
        }
        val recalled = response.optJSONArray("recalls")
        if (recalled != null && recalled.length() != 0) {
            val acknowledgments = mutableListOf<String>()
            var redacted = false
            for (index in 0 until recalled.length()) {
                val row = recalled.getJSONObject(index)
                val id = row.getString("id")
                redacted = store.applyRecall(session.endpoint, id, row.getLong("expires")) || redacted
                acknowledgments.add(id)
            }
            val cleaned = PeaceEngine.get(context).store.chat.cleanDeletedMedia(context)
            if (redacted || cleaned) CallerSms.changed()
            if (cleaned && allowed()) api.acknowledgeRecalls(acknowledgments)
        }
        if (store.saveReceipts(session.endpoint, ids, delivered)) CallerSms.changed()
        val inbox = response.getJSONArray("incoming")
        val saved = mutableListOf<String>()
        var changed = false
        for (index in 0 until inbox.length()) {
            if (!allowed()) break
            try {
                val message = api.incoming(inbox.getJSONObject(index))
                if (!store.alreadyReceived(session.endpoint, message.id)) {
                    val attachment = api.download(context, message, ::allowed)
                    var keep = false
                    try {
                        if (!allowed()) break
                        keep = store.receive(session.endpoint, message, attachment)
                        changed = changed || keep
                    } finally {
                        if (!keep) AttachmentFiles.file(context, attachment).delete()
                    }
                }
                saved.add(message.id)
            } catch (failure: Exception) {
                if (failure is RelayProblem && failure.unauthorized) throw failure
            }
        }
        if (changed) CallerSms.changed()
        if (saved.isNotEmpty() && allowed()) api.acknowledge(saved)
    }

    private fun expire(context: Context, session: RelaySession) {
        if (session(context) != session) return
        prefs(context).edit().remove("token").putBoolean("verified", false).apply()
        schedule(context)
        settingsChanged()
    }

    private fun settingsChanged() = main.post { settingsObservers.toList().forEach { it() } }

    fun online(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun quietly(action: () -> Unit) {
        try { action() } catch (_: IOException) {} catch (_: org.json.JSONException) {}
    }

}

internal fun mediaFailure(error: Exception): String = (error as? RelayProblem)?.text
    ?: listOfNotNull(error.javaClass.simpleName, error.message?.let(::safeMediaError)?.takeIf(String::isNotBlank))
        .joinToString(" · ")

class MediaRelaySyncJob : JobService() {
    private var active: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        active = params
        val running = AtomicBoolean(true)
        cancelled = running
        val started = MediaRelay.sync(this, continueSync = { running.get() }) {
            if (active === params) {
                active = null
                jobFinished(params, false)
            }
        }
        if (!started) active = null
        return started
    }

    private var cancelled: AtomicBoolean? = null

    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params) {
            active = null
            cancelled?.set(false)
        }
        return false
    }
}
