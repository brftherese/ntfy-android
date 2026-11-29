package io.heckel.ntfy.player

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * A pause, stop or end the player couldn't tell infinity (no signal, or the app closing) is kept by Android and sent
 * once the phone is online again, even if the player has gone (own47, 2026-11-28): that report is what carries his
 * place to Nuvio. The owner, of a lost signal losing it: "maybe the lost signal is too bad too". Only the newest
 * report per play is kept; infinity ignores one older than what it already has.
 */
class PlayerReportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val url = inputData.getString(URL) ?: return@withContext Result.failure()
        val json = inputData.getString(JSON) ?: return@withContext Result.failure()
        runCatching {
            http.newCall(Request.Builder().url(url).post(json.toRequestBody("application/json".toMediaType())).build()).execute().use { r ->
                when { r.isSuccessful -> Result.success(); r.code in 400..499 -> Result.failure(); else -> Result.retry() }
            }
        }.getOrElse { if (runAttemptCount < 50) Result.retry() else Result.failure() }
    }

    companion object {
        private const val URL = "url"
        private const val JSON = "json"
        private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        fun enqueue(context: Context, id: String, url: String, json: String) {
            val work = OneTimeWorkRequestBuilder<PlayerReportWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(URL to url, JSON to json)).build()
            WorkManager.getInstance(context).enqueueUniqueWork("player-report-$id", ExistingWorkPolicy.REPLACE, work)
        }
    }
}
