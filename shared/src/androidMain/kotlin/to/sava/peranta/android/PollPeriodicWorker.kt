package to.sava.peranta.android

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import to.sava.peranta.platform.failureForLog
import java.util.concurrent.TimeUnit

/**
 * 受信 topic を一定の間隔で取りに行く WorkManager の周期の仕事（定期取得、§3.2「FCM 経由」）。FCM で起こされなかった
 * ときにも、カーソルから取りに行って状態同期のコマンド（§3.4）を受け取る。
 *
 * 本体は [PerantaFcm.runPeriodicCatchUp] の終わりを待つだけで、常に成功として終える。取得はプロセスの寿命のスコープで
 * 走らせ、WorkManager が仕事を止めても、取得と記録を途中で切らない。取得に失敗しても、やり直しの仕事
 * （[PollCatchUpWorker]）へ回さず、次の周期に任せる。サーバに届かない間に、やり直しが連鎖しないようにするため。
 * 失敗は、起こされた 1 回の記録（§3.2「受信経路の計測」）に残る。
 *
 * 入力を持たないため、WorkManager の記録に受信の中身は残らない。
 */
class PollPeriodicWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val log = Logger.withTag("PollPeriodicWorker")

    override suspend fun doWork(): Result {
        try {
            val result = PerantaFcm.runPeriodicCatchUp(applicationContext)
            log.i { "periodic catch-up finished: result=${result?.let { it::class.simpleName } ?: "failed"}" }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "periodic catch-up failed (${failureForLog(error)})" }
        }
        return Result.success()
    }

    companion object {
        /** 仕事の一意の名前。 */
        private const val UNIQUE_WORK_NAME = "peranta-poll-periodic"

        /** 取りに行く間隔（分）。WorkManager の周期の仕事の下限。 */
        private const val INTERVAL_MINUTES = 15L

        /**
         * 定期取得の仕事を、ネットワーク接続を制約に [INTERVAL_MINUTES] 分おきで登録する。初回の遅れを付けないため、
         * 新しく登録した直後に 1 回目が走る。登録済みなら何もしない（[ExistingPeriodicWorkPolicy.KEEP]）。
         * 登録はプロセスの起動のたびに走るため、登録し直すと、起動のたびに実行中の仕事を取り消して 1 回目をすぐ
         * 走らせ直すことになり、[INTERVAL_MINUTES] 分おきにならない。間隔や制約を変える版では
         * [ExistingPeriodicWorkPolicy.UPDATE] を使う（周期を保ったまま中身を差し替える）。
         * 登録の完了は返す [Operation] で待てる。
         */
        fun schedule(context: Context): Operation {
            val request = PeriodicWorkRequestBuilder<PollPeriodicWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            return WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** 定期取得の仕事を取り消す。取り消しの完了は返す [Operation] で待てる。 */
        fun cancel(context: Context): Operation =
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)

        /**
         * 定期取得の仕事を取り消す（§11「すべての情報の消去」）。消したあとに取りに行かないようにする。
         * 失敗してもほかの消去を止めないよう、ログに残して続ける。
         */
        suspend fun cancelAll(context: Context) {
            try {
                cancel(context.applicationContext).await()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                Logger.withTag("Reset").w(error) { "failed to cancel poll periodic work" }
            }
        }
    }
}
