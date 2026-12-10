package to.sava.peranta.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.sava.peranta.platform.ioDispatcher

/**
 * アプリを更新した直後の受け口（[Intent.ACTION_MY_PACKAGE_REPLACED]）。FCM の購読と定期取得の仕事を設定と突き合わせ
 * （§3.2「FCM 経由」）、presence を告知する（§3.5）。
 *
 * 更新するとプロセスは止められ、利用者がアプリを開くか FCM に起こされるまで起きない。Google Play 開発者サービスの
 * 無い端末は FCM に起こされないため、利用者がアプリを開くまでは、この受け口が更新後の唯一の起動契機になる。定期取得の
 * 仕事の登録もここで行われる。
 *
 * 受信 topic は、設定を読むとき（[androidConfigRepository]）にプロセスで 1 回だけ確定する（§8）。Application の起動で
 * 済んでいるが、この受け口から先に読んでも確定した値を読む。
 */
class PerantaPackageReplacedReceiver : BroadcastReceiver() {

    private val log = Logger.withTag("PackageReplaced")
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val appContext = context.applicationContext
        log.i { "package replaced; syncing fcm subscription and announcing presence" }
        val pendingResult = goAsync()
        scope.launch {
            try {
                // 受け口の処理枠に収めるため、告知と購読の突き合わせをまとめて 1 つの締め切りで区切る。
                // 突き合わせはプロセスの寿命のスコープで続き、告知は次の契機で送り直される（§3.5）。
                withTimeoutOrNull(RECEIVER_WAIT) {
                    val subscription = PerantaFcm.requestSubscriptionSync(appContext)
                    announcePresence(appContext)
                    subscription.join()
                } ?: log.i { "package replaced follow-up still running after $RECEIVER_WAIT" }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
