package to.sava.peranta.android

import android.content.Context
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.MessagingReceiver
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import to.sava.peranta.net.SELF_TEST_MARKER_PREFIX

/**
 * UnifiedPush のブロードキャストを受ける受信口（§3.2）。
 * ディストリビュータ（ntfy アプリ）が Doze 中でもこの receiver を起こし、
 * 払い出しエンドポイントの通知と到達メッセージ（暗号文 Envelope）を届ける。
 */
class PerantaUnifiedPushReceiver : MessagingReceiver() {

    private val log = Logger.withTag("UnifiedPushRecv")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 払い出されたエンドポイント URL を設定へ保存する（§8）。
     * これが自分の受信 topic であり、presence での配布（§3.5）と FCM の購読（§3.2「FCM 経由」）はここを起点にする。
     */
    override fun onNewEndpoint(context: Context, endpoint: PushEndpoint, instance: String) {
        // 受信を閉じたあと（すべての情報の消去の途中、§11）は、消した設定へエンドポイントを書き戻さない。
        if (PerantaReceive.isClosed) {
            log.i { "receive closed; ignoring new endpoint" }
            return
        }
        val appContext = context.applicationContext
        log.i { "new endpoint received (instance=$instance)" }
        androidConfigRepository(appContext).recordUnifiedPushEndpoint(endpoint.url)
        val pendingResult = goAsync()
        scope.launch {
            try {
                // 受け口の処理枠に収めるため、告知と購読の突き合わせをまとめて 1 つの締め切りで区切る。
                // 突き合わせはプロセスの寿命のスコープで続き、告知は次の契機で送り直される（§3.5）。
                withTimeoutOrNull(RECEIVER_WAIT) {
                    val subscription = PerantaFcm.requestSubscriptionSync(appContext)
                    announcePresence(appContext)
                    subscription.join()
                } ?: log.i { "new endpoint follow-up still running after $RECEIVER_WAIT" }
            } finally {
                pendingResult.finish()
            }
        }
    }

    /**
     * 到達メッセージ（暗号文 Envelope）を受信中核へ渡す。
     * 復号成功なら [PerantaReceive] が OS 通知を表示し、失敗ならエラーとして記録する。
     * 受信テストのマーカー（§10.5）は、受信テストの到達に数えずに捨てる。受信テストは FCM で起こされた取得で
     * 判定する（[PerantaSelfTest]）。
     */
    override fun onMessage(context: Context, message: PushMessage, instance: String) {
        val appContext = context.applicationContext
        val rawMessage = message.content.decodeToString()
        if (rawMessage.startsWith(SELF_TEST_MARKER_PREFIX)) return
        val pendingResult = goAsync()
        scope.launch {
            try {
                PerantaReceive.handleEnvelopeCatching(appContext, rawMessage)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onRegistrationFailed(context: Context, reason: FailedReason, instance: String) {
        log.w { "unifiedpush registration failed: reason=$reason instance=$instance" }
        PerantaUnifiedPush.reportRegistrationFailed(context)
    }

    /** エンドポイントを設定から消し、受信 topic を失ったので FCM の購読もやめる（§3.2「FCM 経由」）。 */
    override fun onUnregistered(context: Context, instance: String) {
        // 受信を閉じたあと（すべての情報の消去の途中、§11）は、消した設定を書き戻さない。
        if (PerantaReceive.isClosed) {
            log.i { "receive closed; ignoring unregistration" }
            return
        }
        log.i { "unifiedpush unregistered (instance=$instance)" }
        val appContext = context.applicationContext
        androidConfigRepository(appContext).recordUnifiedPushEndpoint(null)
        val pendingResult = goAsync()
        scope.launch {
            try {
                PerantaFcm.awaitSubscriptionSync(appContext)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
