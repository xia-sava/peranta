package to.sava.peranta.android

import android.content.Context
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import to.sava.peranta.net.FCM_SELF_TEST_TIMEOUT
import to.sava.peranta.net.KtorNtfyClient
import to.sava.peranta.net.SelfTestProbe
import to.sava.peranta.net.SelfTestStatus
import to.sava.peranta.net.createNtfyHttpClient
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollTrigger

/**
 * 受信テストの合格の判定（§10.5）。待機中のマーカーのメッセージ id [awaitedMessageId] を、FCM（または debug ビルド
 * 限定の受け口）に起こされたきっかけの元メッセージの id [triggerMessageId]（`poll_request` の `poll_id`）が指し、
 * その回の取得が成功で終わった（[result]）ときに合格とする。
 *
 * 成功は、取りに行けた結果とする。取得の失敗・カーソルを読めない・想定外の例外（[pollCatchUpNeedsRetry]）と、
 * 取りに行ける設定が無い・受信を閉じた（[PollCatchUpResult.NotConfigured]）は成功に数えない。
 * 待機中のマーカーが無い（[awaitedMessageId] が null）・きっかけに元メッセージの id が無い・id が違うときは合格にしない。
 */
internal fun selfTestPassedByWake(
    awaitedMessageId: String?,
    triggerMessageId: String?,
    result: PollCatchUpResult?,
): Boolean =
    awaitedMessageId != null &&
        awaitedMessageId == triggerMessageId &&
        !pollCatchUpNeedsRetry(result) &&
        result !is PollCatchUpResult.NotConfigured

/**
 * 自己疎通テストの Android 側入口（§10.5）。動作チェックから実行する。プローブ状態を単一に保つためのシングルトン。
 *
 * マーカーを受信 topic へ publish し、そのメッセージ id を `poll_id` に持つ `poll_request` で FCM に起こされた
 * 取得が成功で終わったら合格とする（[onPollWakeFinished]）。マーカーはサーバに残さないため取得の結果には載らず、
 * 取得で受け取ったかでは判定しない。待ち時間は [FCM_SELF_TEST_TIMEOUT]。
 */
object PerantaSelfTest {

    private val probe = SelfTestProbe(timeout = FCM_SELF_TEST_TIMEOUT)
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val log = Logger.withTag("SelfTest")

    /** プローブの現在状態。動作チェックの項目描画がこれを読む。 */
    val status: StateFlow<SelfTestStatus> get() = probe.status

    /**
     * テストを非同期で開始する（実行中は何もしない）。マーカーは、FCM で起こされたときに取りに行くのと同じ受信 topic
     * （[pollReceiveTopicOf]）へ publish する。取りに行ける設定が揃っていなければ、理由をログに残して何もしない。
     */
    fun start(context: Context) {
        val appContext = context.applicationContext
        val config = androidConfigRepository(appContext).load()
        val topic = pollReceiveTopicOf(config) ?: run {
            log.i { "self-test skipped: poll receive not configured" }
            return
        }
        scope.launch {
            val httpClient = createNtfyHttpClient()
            try {
                probe.run(KtorNtfyClient(config, httpClient), topic)
            } finally {
                httpClient.close()
            }
        }
    }

    /**
     * FCM（または debug ビルド限定の受け口）に起こされた取得が終わったときに、きっかけ [trigger] と取得の結果 [result]
     * を受け取る（[PollWake]）。待機中のマーカーについて合格なら（[selfTestPassedByWake]）、到達として完了させる。
     * 待機中のマーカーが無い・合格でないときは何もしない。
     */
    internal fun onPollWakeFinished(trigger: PollTrigger, result: PollCatchUpResult?) {
        probe.awaitedMessageId
            ?.takeIf { awaited -> selfTestPassedByWake(awaited, trigger.messageId, result) }
            ?.let(probe::confirmArrival)
    }
}
