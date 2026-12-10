package to.sava.peranta.android

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.receive.FcmWakeRecord
import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollTrigger
import to.sava.peranta.receive.WakeSource
import to.sava.peranta.receive.fcmWakeRecordOf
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

/** 定期取得の仕事（[PollPeriodicWorker]）をどうするか（[periodicCatchUpActionOf] の判断）。 */
internal enum class PeriodicCatchUpAction {

    /** 登録する。登録済みなら周期を保ったまま残す。 */
    SCHEDULE,

    /** 取り消す。 */
    CANCEL,

    /** 登録も取り消しもしない。 */
    NONE,
}

/**
 * 取りに行ってよいか（[gate]）から、定期取得の仕事（§3.2「FCM 経由」）をどうするかを決める。取りに行けるなら登録し、
 * 取りに行ける設定が無ければ取り消す。受信を閉じたあと（すべての情報の消去の途中）は、消去が取り消すので何もしない。
 */
internal fun periodicCatchUpActionOf(gate: PollReceiveGate): PeriodicCatchUpAction =
    when (gate) {
        is PollReceiveGate.Open -> PeriodicCatchUpAction.SCHEDULE
        PollReceiveGate.NotConfigured -> PeriodicCatchUpAction.CANCEL
        PollReceiveGate.Closed -> PeriodicCatchUpAction.NONE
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
 * [trigger] で取りに行って [result] になった 1 回の、受信経路の計測の記録（§3.2「受信経路の計測」）。
 * [delivery] があれば FCM に起こされたものとし、受け取った時刻・優先度・FCM が受け付けた時刻を残す。無ければ
 * debug ビルド限定の受け口（DEBUG_POLL、§16）から起こしたものとし、[startedAtEpochMillis] を起こされた時刻とする。
 */
internal fun wakeRecordOf(
    trigger: PollTrigger,
    delivery: FcmDelivery?,
    startedAtEpochMillis: Long,
    result: PollCatchUpResult?,
): FcmWakeRecord =
    delivery?.let {
        fcmWakeRecordOf(
            receivedAtEpochMillis = it.receivedAtEpochMillis,
            source = WakeSource.FCM,
            trigger = trigger,
            result = result,
            priority = fcmPriorityOf(it.priority),
            originalPriority = fcmPriorityOf(it.originalPriority),
            fcmSentAtEpochMillis = it.sentAtEpochMillis,
        )
    } ?: fcmWakeRecordOf(
        receivedAtEpochMillis = startedAtEpochMillis,
        source = WakeSource.DEBUG_POLL,
        trigger = trigger,
        result = result,
    )

/**
 * [startedAtEpochMillis] に始めた定期取得で、きっかけを持たずに取りに行って [result] になった 1 回の、受信経路の計測の
 * 記録（§3.2「受信経路の計測」）。FCM の配送の情報も元メッセージの時刻も無いため、始めた時刻を起こされた時刻とし、
 * 優先度・FCM が受け付けた時刻・元メッセージの時刻を持たない。
 */
internal fun periodicWakeRecordOf(startedAtEpochMillis: Long, result: PollCatchUpResult?): FcmWakeRecord =
    fcmWakeRecordOf(
        receivedAtEpochMillis = startedAtEpochMillis,
        source = WakeSource.PERIODIC,
        trigger = PollTrigger(),
        result = result,
    )

/**
 * FCM（または debug ビルド限定の受け口）に起こされたときに取りに行き、受け口の処理枠のうちだけ終わりを待つ
 * （§3.2「FCM 経由」）。
 *
 * 取得は [scope]（プロセスの寿命のスコープ）で始め、[wait] だけ終わりを待つ。終わらなければ、取得は止めずに
 * やり直しの仕事を予約する（[scheduleRetry]）。実行途中のコマンドを途中で切ると、記録済みのため二度と実行されない
 * （§3.4「重複の排除」）。取得がやり直しの対象の結果（[pollCatchUpNeedsRetry]）で終わったときも、終わった時点で
 * 予約する。
 * 取得が終わった時点で、起こされた 1 回を受信経路の計測として記録する（[recordWake]、§3.2「受信経路の計測」）。
 * 待ちきれなかった取得も、終わった時点で記録する。
 * 取得が終わった時点で、きっかけと結果を [onCatchUpFinished] へ渡す。予約と記録より先に渡す。
 *
 * @param catchUp きっかけで取りに行く。想定外の例外で終わったときは null を返す。
 * @param recordWake 起こされた 1 回を記録する。記録の失敗はこの中でログに残し、例外を投げない。
 * @param onCatchUpFinished 取得が終わったときに、きっかけと結果（想定外の例外で終わったときは null）を受け取る。
 *   受信テストの判定（[PerantaSelfTest.onPollWakeFinished]、§10.5）に使う。例外を投げない。
 */
internal class PollWake(
    private val scope: CoroutineScope,
    private val catchUp: suspend (PollTrigger) -> PollCatchUpResult?,
    private val scheduleRetry: suspend () -> Unit,
    private val recordWake: suspend (FcmWakeRecord) -> Unit,
    private val onCatchUpFinished: (PollTrigger, PollCatchUpResult?) -> Unit,
    private val wait: Duration = RECEIVER_WAIT,
    private val log: Logger = Logger.withTag("PollWake"),
    private val now: () -> Long = ::nowEpochMillis,
) {

    /**
     * [trigger] で取りに行く。[delivery] は FCM の配送の情報で、ログと記録に添える（FCM 以外から起こされたときは null）。
     */
    suspend fun handle(trigger: PollTrigger, delivery: FcmDelivery?) {
        val startedAt = now()
        val running = scope.async {
            catchUp(trigger).also { result ->
                onCatchUpFinished(trigger, result)
                if (pollCatchUpNeedsRetry(result)) scheduleRetry()
                recordWake(wakeRecordOf(trigger, delivery, startedAt, result))
            }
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
