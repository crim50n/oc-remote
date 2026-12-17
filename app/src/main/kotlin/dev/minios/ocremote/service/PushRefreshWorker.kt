package dev.minios.ocremote.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.minios.ocremote.OpenCodeApp
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class PushRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return try {
            if ((applicationContext as OpenCodeApp).pushTransport.reconcile()) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("PushRefresh", "Push renewal failed: ${e.javaClass.simpleName}")
            Result.retry()
        }
    }

    companion object {
        private const val NAME = "push_renew"
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context, enabled: Boolean) {
            val work = WorkManager.getInstance(context)
            if (!enabled) {
                work.cancelUniqueWork(NAME)
                return
            }
            work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<PushRefreshWorker>(12, TimeUnit.HOURS).setConstraints(online)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build())
        }

        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("push_token", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<PushRefreshWorker>().setConstraints(online)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build())
        }

        fun retryLater(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("push_token", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<PushRefreshWorker>().setConstraints(online)
                    .setInitialDelay(1, TimeUnit.MINUTES)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build())
        }
    }
}
