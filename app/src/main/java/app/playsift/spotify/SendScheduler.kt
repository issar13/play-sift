package app.playsift.spotify

import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface SendWorkState {
    data object Idle : SendWorkState

    /** [total] is 0 until the songs are read. */
    data class Matching(val done: Int, val total: Int) : SendWorkState

    data object Publishing : SendWorkState

    /** Spotify asked the send to wait; the notification says for about how long. */
    data class WaitingForSpotify(val seconds: Long) : SendWorkState

    /** A paused send is queued to run again by itself once Spotify's lockout is over. */
    data object Scheduled : SendWorkState
}

enum class StartOutcome { Started, AlreadyRunning }

/** Starts, watches and stops the one send that may run at a time. */
interface SendScheduler {
    val state: Flow<SendWorkState>

    suspend fun start(request: SendRequest): StartOutcome

    /** Queues the same send, with its saved request, to run again after [delay] once there is a network. */
    suspend fun scheduleResume(delay: Duration)

    fun cancel()
}

const val SEND_UNIQUE_WORK_NAME = "spotify-send"
const val SEND_RESUME_TAG = "spotify-send-resume"
const val PROGRESS_DONE = "done"
const val PROGRESS_TOTAL = "total"
const val PROGRESS_PUBLISHING = "publishing"

class WorkManagerSendScheduler(private val workManager: WorkManager, private val store: SendStore) : SendScheduler {
    /** One start at a time, so a second tap cannot overwrite the saved request of a send that is about to be queued. */
    private val admission = Mutex()

    override val state: Flow<SendWorkState> =
        workManager.getWorkInfosForUniqueWorkFlow(SEND_UNIQUE_WORK_NAME).map { infos ->
            val unfinished = infos.filterNot { it.state.isFinished }
            (unfinished.firstOrNull { it.state == WorkInfo.State.RUNNING } ?: unfinished.firstOrNull())?.let(::stateOf) ?: SendWorkState.Idle
        }

    /**
     * Refuses while a send is queued or running; a paused send waiting for its time is replaced. The request is saved first
     * because ticked songs do not fit in work input data.
     */
    override suspend fun start(request: SendRequest): StartOutcome =
        admission.withLock {
            if (state.first() !in setOf(SendWorkState.Idle, SendWorkState.Scheduled)) return@withLock StartOutcome.AlreadyRunning
            store.clearSaved()
            store.saveRequest(request)
            val work = OneTimeWorkRequestBuilder<SpotifySendWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            workManager.enqueueUniqueWork(SEND_UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, work).await()
            StartOutcome.Started
        }

    /** Appended to the send that is finishing, so the delay counts from its end; not expedited, because expedited work cannot wait. */
    override suspend fun scheduleResume(delay: Duration) {
        val work = OneTimeWorkRequestBuilder<SpotifySendWorker>()
            .setInitialDelay(delay.toMillis(), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(SEND_RESUME_TAG)
            .build()
        workManager.enqueueUniqueWork(SEND_UNIQUE_WORK_NAME, ExistingWorkPolicy.APPEND, work).await()
    }

    override fun cancel() {
        workManager.cancelUniqueWork(SEND_UNIQUE_WORK_NAME)
    }

    private fun stateOf(info: WorkInfo): SendWorkState =
        when {
            SEND_RESUME_TAG in info.tags && info.state != WorkInfo.State.RUNNING -> SendWorkState.Scheduled
            info.progress.getBoolean(PROGRESS_PUBLISHING, false) -> SendWorkState.Publishing
            else -> SendWorkState.Matching(info.progress.getInt(PROGRESS_DONE, 0), info.progress.getInt(PROGRESS_TOTAL, 0))
        }
}
