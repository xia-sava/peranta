package to.sava.peranta.net

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import to.sava.peranta.model.newPayloadId
import to.sava.peranta.model.nowEpochMillis
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** 自己疎通テストのマーカー接頭辞。これで始まるメッセージは受信パイプラインに入れない。 */
const val SELF_TEST_MARKER_PREFIX: String = "peranta-selftest:"

/** マーカーの到達を待つ時間の既定（Desktop、WebSocket の購読で受け取る）。ntfy の即時配信は通常 1〜2 秒で届く。 */
val SELF_TEST_TIMEOUT: Duration = 5.seconds

/**
 * Android でマーカーの到達を待つ時間（§10.5）。マーカーの publish で FCM に起こされた取得が終わるまでを待つため、
 * FCM の配送・取得・元メッセージが取得結果に無かったときの 1 秒後の取り直し（§3.2「FCM 経由」）を見込む。
 * マーカーはサーバに残さないため、取り直しは毎回起きる。
 */
val FCM_SELF_TEST_TIMEOUT: Duration = 10.seconds

/** 1 回のテストの結末。 */
sealed interface SelfTestResult {
    data object Delivered : SelfTestResult
    data class PublishRejected(val status: Int) : SelfTestResult
    data object PublishFailed : SelfTestResult
    data object Timeout : SelfTestResult
}

/** プローブの現在状態。動作チェックの項目描画がこれを読む。 */
sealed interface SelfTestStatus {
    data object NotRun : SelfTestStatus
    data object Running : SelfTestStatus
    data class Done(val result: SelfTestResult, val atEpochMillis: Long) : SelfTestStatus
}

/**
 * 自己疎通テストのプローブ中核。自分の受信 topic へ平文マーカーを publish し、マーカーの到達を [timeout] まで待って
 * 結果を分類する。到達は次のどちらかで確かめる。
 * - 受け口が受け取ったメッセージをマーカーとして横取りする（[consumeMarker]。Desktop の WebSocket の購読）。
 * - 呼び出し側が、publish の応答にあったマーカーのメッセージ id（[awaitedMessageId]）で到達を確かめる
 *   （[confirmArrival]。Android の FCM で起こされた取得）。
 *
 * 復号・タイムライン追記・OS 通知は一切経由しない。マーカーは後から読まれる必要が無いため、
 * サーバに残さない（`cache = false`）。
 */
class SelfTestProbe(
    private val timeout: Duration = SELF_TEST_TIMEOUT,
    private val nonceGen: () -> String = ::newPayloadId,
    private val now: () -> Long = ::nowEpochMillis,
    private val log: Logger = Logger.withTag("SelfTest"),
) {

    private val _status = MutableStateFlow<SelfTestStatus>(SelfTestStatus.NotRun)
    val status: StateFlow<SelfTestStatus> = _status.asStateFlow()

    /**
     * 待機中のマーカー。[messageId] は publish の応答にあったメッセージ id で、応答を受け取るまでと、応答から id を
     * 読めなかったときは null。
     */
    private class Pending(val nonce: String, val arrival: CompletableDeferred<Unit>, val messageId: String? = null)

    @Volatile
    private var pending: Pending? = null

    /**
     * 待機中のマーカーのメッセージ id（publish の応答にあったもの）。待機中のマーカーが無い・応答をまだ受け取っていない・
     * 応答から id を読めなかったときは null。
     */
    val awaitedMessageId: String? get() = pending?.messageId

    /**
     * テストを 1 回実行する。実行中に再度呼ばれた場合は開始せず、状態を壊さないまま
     * 直近の完了結果（無ければ [SelfTestResult.Timeout]）を返す。
     */
    suspend fun run(ntfy: NtfyClient, topic: String): SelfTestResult {
        val previous = _status.value
        if (previous is SelfTestStatus.Running || !_status.compareAndSet(previous, SelfTestStatus.Running)) {
            return (_status.value as? SelfTestStatus.Done)?.result ?: SelfTestResult.Timeout
        }

        val nonce = nonceGen()
        val arrival = CompletableDeferred<Unit>()
        pending = Pending(nonce, arrival)

        try {
            val result = try {
                val messageId = ntfy.publish(topic, SELF_TEST_MARKER_PREFIX + nonce, cache = false)
                pending = Pending(nonce, arrival, messageId)
                if (withTimeoutOrNull(timeout) { arrival.await() } != null) {
                    SelfTestResult.Delivered
                } else {
                    SelfTestResult.Timeout
                }
            } catch (rejected: NtfyPublishException) {
                SelfTestResult.PublishRejected(rejected.status)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                // 例外そのものは流さない。ktor の例外メッセージには接続先 URL（＝完全な topic）が載る（§11）。
                log.w { "self-test publish failed (${error::class.simpleName})" }
                SelfTestResult.PublishFailed
            }
            _status.value = SelfTestStatus.Done(result, now())
            return result
        } finally {
            pending = null
            // キャンセル等で Done を設定できずに抜けた場合、Running のまま固着させず元の状態へ戻す。
            if (_status.value is SelfTestStatus.Running) {
                _status.value = previous
            }
        }
    }

    /**
     * 受信メッセージがマーカーなら常に true を返す（呼び出し側が破棄する）。
     * 待機中のマーカーと nonce が一致すれば到達として完了させる。マーカーでなければ false。
     */
    fun consumeMarker(rawMessage: String): Boolean {
        if (!rawMessage.startsWith(SELF_TEST_MARKER_PREFIX)) return false
        val nonce = rawMessage.removePrefix(SELF_TEST_MARKER_PREFIX)
        val current = pending
        if (current != null && current.nonce == nonce) {
            current.arrival.complete(Unit)
            log.d { "self-test marker matched" }
        } else {
            log.d { "self-test marker discarded (no matching pending)" }
        }
        return true
    }

    /**
     * メッセージ id が [messageId] のマーカーが届いたものとして、待機中のマーカーを到達で完了させる。
     * 待機中のマーカーのメッセージ id（[awaitedMessageId]）と違うとき・待機中のマーカーが無いときは何もしない。
     */
    fun confirmArrival(messageId: String) {
        val current = pending
        if (current == null || current.messageId != messageId) {
            log.d { "self-test arrival discarded (no matching pending)" }
            return
        }
        current.arrival.complete(Unit)
        log.d { "self-test arrival confirmed by message id" }
    }
}
