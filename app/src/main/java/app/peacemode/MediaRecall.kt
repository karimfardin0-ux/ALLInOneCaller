package app.peacemode

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.IOException
import java.util.concurrent.Executors

internal object MediaRecall {
    private const val JOB = 142511
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun resume(context: Context) {
        val app = context.applicationContext
        run(app) { retry ->
            platformOr("Cannot schedule attachment deletion", Unit) {
                if (retry) {
                    val scheduler = app.getSystemService(JobScheduler::class.java) ?: return@platformOr
                    if (scheduler.getPendingJob(JOB) == null) {
                        scheduler.schedule(JobInfo.Builder(JOB, ComponentName(app, MediaRecallJob::class.java))
                            .setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                            .setMinimumLatency(MINUTE).build())
                    }
                }
            }
        }
    }

    fun run(context: Context, finished: (Boolean) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val retry = platformOr("Cannot read attachment deletions", true) { flush(app) }
            main.post { finished(retry) }
        }
    }

    private fun flush(context: Context): Boolean {
        val store = PeaceEngine.get(context).store.media
        var retry = false
        for (item in store.pendingRecalls()) {
            val error = try {
                if (!MediaRelay.online(context)) throw IOException("Waiting for internet to revoke the attachment.")
                revoke(context, item)
                null
            } catch (failure: Exception) {
                val status = (failure as? RelayProblem)?.httpStatus
                retry = retry || failure is IOException && (failure !is RelayProblem ||
                    status == 408 || status == 429 || status != null && status >= 500)
                val text = if (failure.javaClass == IOException::class.java) failure.message.orEmpty() else mediaFailure(failure)
                Log.w("PeaceModeMedia", "Recall ${item.id} · $text")
                "Remote deletion pending · $text"
            }
            store.finishRecall(item.id, error)
            CallerSms.changed()
        }
        return retry
    }

    private fun revoke(context: Context, item: PendingMediaRecall) {
        if (item.endpoint == PublicMediaHost.ORIGIN) {
            PublicMediaHost.revoke(item.relayId, requireNotNull(item.deleteToken))
        } else if (item.endpoint.endsWith("|node")) {
            val origin = mediaRelayOrigin(item.endpoint.substringBefore('|'))
                ?: throw RelayProblem("The original Node relay address is invalid.")
            NodeMediaRelay(origin).revoke(item.relayId, requireNotNull(item.deleteToken))
        } else {
            val session = MediaRelay.session(context)?.takeIf { it.endpoint == item.endpoint }
                ?: throw RelayProblem("Verify your number again on the original relay, then retry.")
            MediaRelayApi(session.origin, session.token).recall(item.relayId)
        }
    }
}

class MediaRecallJob : JobService() {
    private var running: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = params
        MediaRecall.run(this) { retry ->
            if (running === params) {
                running = null
                jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (running === params) running = null
        return true
    }
}
