package uiam.p5g.telemetry

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import uiam.p5g.data.db.DatabaseManager
import uiam.p5g.data.preferences.SettingsManager
import java.util.concurrent.atomic.AtomicBoolean

data class AutoSyncStatus(
    val timestampMs: Long,
    val success: Boolean,
    val message: String
)

/**
 * Pushes measurement data to the statistics server automatically.
 *
 * Every run asks the server what it already has (`/api/sync/state`) and uploads only the
 * difference through `/api/ingest`, so retries are harmless and a wiped server gets refilled.
 * Requests are coalesced: while one upload runs, further requests just schedule one more pass.
 */
object AutoSyncManager {

    private const val TAG = "AutoSync"
    private const val SAMPLE_CHUNK = 2000
    private const val QOE_CHUNK = 50
    private const val RETRY_MIN_MS = 30_000L
    private const val RETRY_MAX_MS = 15 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val pending = AtomicBoolean(false)
    private val client by lazy { StatisticsSyncClient() }

    @Volatile private var appContext: Context? = null
    @Volatile private var retryJob: Job? = null
    @Volatile private var retryDelayMs = RETRY_MIN_MS

    private val _status = MutableStateFlow<AutoSyncStatus?>(null)
    val status: StateFlow<AutoSyncStatus?> = _status

    /** Call once from Application.onCreate: uploads pending data whenever a network becomes available. */
    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val connectivity = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        try {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    requestSync(ctx, "network available")
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Could not register network callback: ${e.message}")
            requestSync(ctx, "app start")
        }
    }

    fun requestSync(context: Context, reason: String) {
        val ctx = appContext ?: context.applicationContext.also { appContext = it }
        if (!SettingsManager.getInstance(ctx).isAutoSyncEnabled) return
        Log.d(TAG, "Sync requested: $reason")
        pending.set(true)
        launchWorker(ctx)
    }

    private fun launchWorker(ctx: Context) {
        scope.launch {
            if (!mutex.tryLock()) return@launch
            try {
                while (pending.getAndSet(false)) {
                    runOnce(ctx)
                }
            } finally {
                mutex.unlock()
            }
            // A request may have arrived after the loop's last check but before unlock.
            if (pending.get()) launchWorker(ctx)
        }
    }

    private fun runOnce(ctx: Context) {
        val settings = SettingsManager.getInstance(ctx)
        if (!settings.isAutoSyncEnabled) return
        val db = DatabaseManager.getInstance(ctx)
        val baseUrl = settings.statisticsServerUrl
        val deviceId = settings.statisticsDeviceId

        try {
            val remote = client.fetchState(baseUrl, deviceId)
            val plan = AutoSyncPlanner.plan(
                localSessions = db.getAllSessions(),
                localMaxSampleId = db.getMaxSampleIdPerSession(),
                localQoeIds = db.getAllQoeResults().map { it.id },
                remote = remote
            )
            if (plan.isEmpty) {
                onSuccess("Up to date")
                return
            }

            var sentSamples = 0
            for (upload in plan.sessions) {
                var afterId = upload.afterSampleId
                var first = true
                while (true) {
                    val chunk = db.getSamplesForSessionAfter(upload.session.id, afterId, SAMPLE_CHUNK)
                    // The first request always goes out so new sessions / metadata changes are registered.
                    if (chunk.isEmpty() && !first) break
                    client.ingest(baseUrl, deviceId, listOf(upload.session to chunk), emptyList())
                    sentSamples += chunk.size
                    first = false
                    if (chunk.size < SAMPLE_CHUNK) break
                    afterId = chunk.last().id
                }
            }

            val qoeById = db.getAllQoeResults().associateBy { it.id }
            val qoeToSend = plan.qoeIds.mapNotNull { qoeById[it] }
            qoeToSend.chunked(QOE_CHUNK).forEach { chunk ->
                client.ingest(baseUrl, deviceId, emptyList(), chunk)
            }

            onSuccess("Sent ${plan.sessions.size} session(s), $sentSamples sample(s), ${qoeToSend.size} QoE test(s)")
        } catch (e: Exception) {
            onFailure(ctx, e)
        }
    }

    private fun onSuccess(message: String) {
        Log.i(TAG, message)
        retryDelayMs = RETRY_MIN_MS
        retryJob?.cancel()
        retryJob = null
        _status.value = AutoSyncStatus(System.currentTimeMillis(), true, message)
    }

    private fun onFailure(ctx: Context, e: Exception) {
        val message = e.message ?: e.javaClass.simpleName
        Log.w(TAG, "Auto sync failed: $message")
        _status.value = AutoSyncStatus(System.currentTimeMillis(), false, message)
        if (retryJob?.isActive == true) return
        val wait = retryDelayMs
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(RETRY_MAX_MS)
        retryJob = scope.launch {
            delay(wait)
            requestSync(ctx, "retry after failure")
        }
    }
}
