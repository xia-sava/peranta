package to.sava.peranta.android

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollTrigger
import to.sava.peranta.roster.topicOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * 受け口（FCM の受け口・ブロードキャストの受け口）が、プロセスの寿命のスコープで始めた処理の終わりを待つ時間
 * （§3.2「FCM 経由」）。FCM の SDK は受け口の処理を 20 秒まで待つが、Doze 中に高優先度のメッセージで与えられる
 * 通信の一時的な許可は短いため、保守的に短く取る。待ちきれなくても処理は止めない。
 */
internal val RECEIVER_WAIT: Duration = 9.seconds

/**
 * FCM で起こされたときに取りに行く受信 topic（§3.2「FCM 経由」）。購読すべき FCM topic もこれと同じ。
 * UnifiedPush のエンドポイントの topic で、取りに行って受信処理へ渡せるだけの設定（端末名・共有鍵・keyId に加え、
 * 取りに行く先のホストとアクセストークン、エンドポイント）が揃っていなければ null を返す。
 * [PerantaConfig.isReadyForUnifiedPushReceive] は ntfy への接続を ntfy アプリに任せるためホストとトークンを見ないので、
 * それとは別に持つ。
 */
internal fun pollReceiveTopicOf(config: PerantaConfig): String? =
    config.takeIf { it.isReadyForUnifiedPushReceive && it.host.isNotBlank() && !it.accessToken.isNullOrBlank() }
        ?.unifiedPushEndpoint
        ?.let(::topicOf)
        ?.takeIf { it.isNotBlank() }

/** 取りに行ってよいか（[pollReceiveGate] の判断）。 */
internal sealed interface PollReceiveGate {

    /** 受信を閉じた（すべての情報の消去の途中）。取りに行かない。 */
    data object Closed : PollReceiveGate

    /** 取りに行ける設定が揃っていない。取りに行かない。 */
    data object NotConfigured : PollReceiveGate

    /** [topic] を取りに行ってよい。 */
    data class Open(val topic: String) : PollReceiveGate
}

/** 受信を閉じたか（[closed]）と設定（[config]）から、取りに行ってよいかを決める。閉じていれば設定に依らず取りに行かない。 */
internal fun pollReceiveGate(closed: Boolean, config: PerantaConfig): PollReceiveGate =
    when {
        closed -> PollReceiveGate.Closed
        else -> pollReceiveTopicOf(config)?.let { PollReceiveGate.Open(it) } ?: PollReceiveGate.NotConfigured
    }

/**
 * 取りに行く受信 topic。受信を閉じたあと（[closed]）と、取りに行ける設定が無いときは null（[pollReceiveGate]）。
 * 取得（[to.sava.peranta.receive.PollCatchUp]）に渡す受信 topic で、null なら取りに行かず、カーソルも置かない。
 */
internal fun pollReceiveTopicUnlessClosed(closed: Boolean, config: PerantaConfig): String? =
    (pollReceiveGate(closed, config) as? PollReceiveGate.Open)?.topic

/**
 * 取りに行って受け取ったメッセージを受信処理へ渡せない理由。渡せるなら null。受信を閉じたあと（[closed]）と、
 * 復号と表示に要る設定（[PerantaConfig.isReadyForUnifiedPushReceive]）が無いときは渡せない。渡せないときは、
 * 渡し終えた扱いにしないよう呼び出し側が例外にする。
 */
internal fun pollDeliveryBlocker(closed: Boolean, config: PerantaConfig): String? =
    when {
        closed -> "receive closed"
        !config.isReadyForUnifiedPushReceive -> "receive not configured"
        else -> null
    }

/**
 * 取得の結果 [result] が、やり直しの仕事の対象か。null は取得が想定外の例外で終わったことを表す。
 * 取得の失敗（[PollCatchUpResult.FetchFailed]）と、カーソルを読めずに取りに行けなかったとき
 * （[PollCatchUpResult.CursorUnavailable]）にやり直す。
 */
internal fun pollCatchUpNeedsRetry(result: PollCatchUpResult?): Boolean =
    result == null || result is PollCatchUpResult.FetchFailed || result is PollCatchUpResult.CursorUnavailable

/**
 * きっかけ [trigger] で取りに行った結果 [result] のあとで、FCM 購読を解除すべき topic。無ければ null。
 * きっかけの topic が今の受信 topic と違ったとき（[PollCatchUpResult.StaleTopic]）と、取りに行ける設定が無いのに
 * topic 付きのきっかけで起こされたとき（[PollCatchUpResult.NotConfigured]）に、その topic を解除する。
 * 受信を閉じたあと（[closed]）は、消去が購読を手放すので解除しない。
 */
internal fun staleTopicAfterCatchUp(result: PollCatchUpResult?, trigger: PollTrigger, closed: Boolean): String? =
    when {
        closed -> null
        result is PollCatchUpResult.StaleTopic -> result.topic
        result is PollCatchUpResult.NotConfigured -> trigger.topic
        else -> null
    }

/**
 * FCM（または debug ビルド限定の受け口）に起こされたときに取りに行き、受け口の処理枠のうちだけ終わりを待つ
 * （§3.2「FCM 経由」）。
 *
 * 取得は [scope]（プロセスの寿命のスコープ）で始め、[wait] だけ終わりを待つ。終わらなければ、取得は止めずに
 * やり直しの仕事を予約する（[scheduleRetry]）。実行途中のコマンドを途中で切ると、記録済みのため二度と実行されない
 * （§3.4「重複の排除」）。取得がやり直しの対象の結果（[pollCatchUpNeedsRetry]）で終わったときも、終わった時点で
 * 予約する。
 *
 * @param catchUp きっかけで取りに行く。想定外の例外で終わったときは null を返す。
 */
internal class PollWake(
    private val scope: CoroutineScope,
    private val catchUp: suspend (PollTrigger) -> PollCatchUpResult?,
    private val scheduleRetry: suspend () -> Unit,
    private val wait: Duration = RECEIVER_WAIT,
    private val log: Logger = Logger.withTag("PollWake"),
    private val now: () -> Long = ::nowEpochMillis,
) {

    /** [trigger] で取りに行く。[delivery] は FCM の配送の情報で、ログに添える（FCM 以外から起こされたときは null）。 */
    suspend fun handle(trigger: PollTrigger, delivery: FcmDelivery?) {
        val startedAt = now()
        val running = scope.async {
            catchUp(trigger).also { result -> if (pollCatchUpNeedsRetry(result)) scheduleRetry() }
        }
        val finished = withTimeoutOrNull(wait) { running.join() } != null
        val waited = (now() - startedAt).milliseconds
        if (!finished) {
            log.i { "poll wake still running after $waited; scheduling catch-up work ($delivery)" }
            scheduleRetry()
            return
        }
        val result = running.await()
        log.i { "poll wake handled in $waited: result=${result?.let { it::class.simpleName } ?: "failed"} ($delivery)" }
    }
}
