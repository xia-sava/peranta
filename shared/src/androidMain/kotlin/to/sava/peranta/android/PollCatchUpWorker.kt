package to.sava.peranta.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import to.sava.peranta.receive.DeliveryRoute
import to.sava.peranta.receive.PollTrigger
import java.util.concurrent.TimeUnit

/**
 * FCM で起こされたときの取得をやり直す WorkManager の仕事（§3.2「FCM 経由」）。きっかけ（topic・時刻・元メッセージの
 * id）を持たず、カーソルから取りに行く（[PerantaReceive.catchUp]）。受け取ったメッセージは、やり直しの経路
 * （[DeliveryRoute.RETRY]）として受信経路の計測に記録する（§3.2「受信経路の計測」）。
 *
 * 取得はプロセスの寿命のスコープで走らせ（[PerantaFcm.startCatchUp]）、この仕事はその終わりを待つ。WorkManager が
 * 仕事を止めても、実行途中のコマンドを途中で切らない。取得に失敗したときと、カーソルを読めなかったときは、
 * 指数バックオフでやり直す。
 *
 * 入力を持たないため、WorkManager の記録に受信の中身は残らない。
 */
class PollCatchUpWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val log = Logger.withTag("PollCatchUpWorker")

    override suspend fun doWork(): Result {
        if (runAttemptCount >= MAX_ATTEMPTS) {
            log.w { "poll catch-up attempts exhausted ($runAttemptCount); giving up" }
            return Result.failure()
        }
        val result = PerantaFcm.startCatchUp(applicationContext, PollTrigger(), DeliveryRoute.RETRY).await()
        if (pollCatchUpNeedsRetry(result)) {
            log.w { "poll catch-up failed (attempt ${runAttemptCount + 1}/$MAX_ATTEMPTS); backing off" }
            return Result.retry()
        }
        log.i { "poll catch-up finished: result=${result?.let { it::class.simpleName }}" }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle(NOTIFICATION_TITLE)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        return ForegroundInfo(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    companion object {
        /**
         * 仕事の一意の名前。予約済み・実行中の仕事があれば新たに積まない（[ExistingWorkPolicy.KEEP]）。
         * 仕事はきっかけを持たず、走った時点のカーソルから全部を取りに行くため、予約済みの 1 本が後から届いた分も拾う。
         * 実行中の仕事と重なったきっかけは、受け口が始めた取得がプロセスの中で続いていて、取得の排他により実行中の
         * 仕事の取得の後に回るため、後から届いた分もそこで拾う。その取得が失敗したときは、終わった時点で予約し直す。
         */
        private const val UNIQUE_WORK_NAME = "peranta-poll-catch-up"

        /**
         * これ以上の runAttemptCount に達したら諦める。サーバが止まっている間は ntfy から FCM も送られず、
         * 復旧後に届く次のきっかけがカーソルから全部を取りに行くため、長く粘らない。
         */
        private const val MAX_ATTEMPTS = 5

        private const val CHANNEL_ID = "peranta-poll-catch-up"
        private const val CHANNEL_NAME = "受信のやり直し"
        private const val NOTIFICATION_TITLE = "受信のやり直し中"
        private const val NOTIFICATION_ID = 4202

        /**
         * やり直しの仕事を expedited で予約する（ネットワーク接続を制約に指数バックオフ）。予約済みなら積まない。
         * 予約の完了は返す [Operation] で待てる。
         */
        fun enqueue(context: Context): Operation {
            val request = OneTimeWorkRequestBuilder<PollCatchUpWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            return WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        /**
         * やり直しの仕事を取り消す（§11「すべての情報の消去」）。消したあとに取りに行かないようにする。
         * 失敗してもほかの消去を止めないよう、ログに残して続ける。
         */
        suspend fun cancelAll(context: Context) {
            try {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME).await()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                Logger.withTag("Reset").w(error) { "failed to cancel poll catch-up work" }
            }
        }
    }
}
