package tv.own.owntv.hub

import android.content.Context
import android.media.AudioManager
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import tv.own.owntv.R
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.sync.SyncContentTypes
import tv.own.owntv.core.sync.work.CatalogSyncScheduler
import java.util.concurrent.TimeUnit

/**
 * DROPZ TV: "Ressincronizar e remover títulos ausentes" by itself, twice a day.
 *
 * The provider sometimes renumbers its whole catalog. A normal sync then keeps the old rows (its
 * catalog-shrink guard refuses to delete more than half a list) and every title shows up twice, the old
 * copy no longer playing. This runs the clean resync every 12 hours instead of waiting for someone to
 * find it in the menus — and never while something is playing: then it tries again 30 minutes later.
 * The syncer still skips the prune when the provider's answer was incomplete, so a failed download
 * never empties the list.
 */
class AutoCleanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params), KoinComponent {

    override suspend fun doWork(): Result {
        if (isPlaying(applicationContext)) {
            Log.i(TAG, "playing, trying again later")
            return Result.retry()
        }
        val cameras = applicationContext.getString(R.string.dropz_cameras_source)
        val scheduler = get<CatalogSyncScheduler>()
        get<SourceDao>().getAllOnce()
            .filter { it.name != cameras }
            .forEach { source ->
                Log.i(TAG, "clean resync sourceId=${source.id}")
                scheduler.enqueueSync(
                    source.id,
                    reason = REASON,
                    contentTypes = SyncContentTypes.enabledOf(source),
                    forcePrune = true,
                    policy = ExistingWorkPolicy.KEEP, // a sync already running is left alone
                )
            }
        return Result.success()
    }

    companion object {
        private const val TAG = "AutoClean"
        private const val WORK = "dropz-auto-clean"
        private const val REASON = "dropz_auto_clean"
        private const val EVERY_HOURS = 12L
        private const val FIRST_DELAY_HOURS = 1L
        private const val RETRY_MINUTES = 30L

        fun isPlaying(context: Context): Boolean =
            runCatching { context.getSystemService(AudioManager::class.java)?.isMusicActive == true }.getOrDefault(false)

        /** Called on every app start; KEEP leaves an existing schedule as it is. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AutoCleanWorker>(EVERY_HOURS, TimeUnit.HOURS)
                .setInitialDelay(FIRST_DELAY_HOURS, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_MINUTES, TimeUnit.MINUTES)
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
            }.onFailure { Log.w(TAG, "schedule failed", it) }
        }
    }
}
