package to.sava.peranta.receive

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import to.sava.peranta.platform.failureForLog

/**
 * 受信経路の計測の記録を覚えておく時間（§11）。直近 7 日の集計（§10.5）が、期間の始まりに届いたメッセージについて、
 * ntfy の保持の 24 時間のうちに遅れて届く分の記録まで確実に覆えるよう、1 日長く取る。
 */
const val DELIVERY_RECORD_RETENTION_MILLIS: Long = 8 * 24 * 60 * 60 * 1000L

/**
 * 受信経路の計測の記録の件数の上限（§11）。ふだんの流量では保持期間より先に効かない安全弁で、受け取ったメッセージ
 * 1 通につき記録が 3 件（FCM に起こされた 1 回と、同じメッセージを取りに行った 2 回分の受信処理）付くことを見込み、
 * 1 日 400 通を 8 日分覆う。
 */
const val DELIVERY_RECORD_CAPACITY: Int = 10_000

/** 受信処理へ渡したメッセージの経路（§3.2）。 */
@Serializable
enum class DeliveryRoute {
    /** UnifiedPush（ntfy アプリ）から渡された。 */
    @SerialName("unifiedPush")
    UNIFIED_PUSH,

    /** FCM（または debug ビルド限定の受け口）に起こされて、ntfy へ取りに行った。 */
    @SerialName("fcm")
    FCM,

    /** やり直しの仕事で、ntfy へ取りに行った。 */
    @SerialName("retry")
    RETRY,

    /** 定期取得で、ntfy へ取りに行った。 */
    @SerialName("periodic")
    PERIODIC,
}

/** 受信処理の結果の種別（[ReceiveOutcome] の具象型）。 */
@Serializable
enum class DeliveryOutcome {
    @SerialName("processed")
    PROCESSED,

    @SerialName("duplicate")
    DUPLICATE,

    @SerialName("expired")
    EXPIRED,

    @SerialName("notForMe")
    NOT_FOR_ME,

    @SerialName("ignored")
    IGNORED,

    @SerialName("intercepted")
    INTERCEPTED,

    @SerialName("unreadable")
    UNREADABLE,
}

/** FCM のメッセージの優先度。 */
@Serializable
enum class FcmPriority {
    @SerialName("high")
    HIGH,

    @SerialName("normal")
    NORMAL,

    /** high・normal のどちらでもない。 */
    @SerialName("unknown")
    UNKNOWN,
}

/** 取りに行くよう起こしたもの。 */
@Serializable
enum class WakeSource {
    /** FCM の受け口。 */
    @SerialName("fcm")
    FCM,

    /** debug ビルド限定の受け口（DEBUG_POLL、§16）。集計から除く。 */
    @SerialName("debugPoll")
    DEBUG_POLL,

    /** 定期取得。 */
    @SerialName("periodic")
    PERIODIC,
}

/** 起こされて取りに行った結果の種別（[PollCatchUpResult] の具象型）。 */
@Serializable
enum class WakeResult {
    @SerialName("fetched")
    FETCHED,

    @SerialName("fetchFailed")
    FETCH_FAILED,

    @SerialName("cursorUnavailable")
    CURSOR_UNAVAILABLE,

    @SerialName("cursorInitialized")
    CURSOR_INITIALIZED,

    @SerialName("notConfigured")
    NOT_CONFIGURED,

    @SerialName("staleTopic")
    STALE_TOPIC,

    /** 取得が想定外の例外で終わった。 */
    @SerialName("failed")
    FAILED,
}

/**
 * 受信経路の計測の記録 1 件（§3.2「受信経路の計測」・§11）。FCM の優先度の引き下げと、定期取得・やり直しで届いた
 * メッセージの量を見るために残す。
 * 本文・タイトル・topic・パッケージ名・トークンは持たない。
 */
@Serializable
sealed class DeliveryRecord {

    /** この端末が受け取った時刻（エポックミリ秒、端末の時計）。保持期間と集計の期間はこれで見る。 */
    abstract val receivedAtEpochMillis: Long
}

/** FCM（または debug ビルド限定の受け口）に起こされて取りに行った 1 回。 */
@Serializable
@SerialName("fcmWake")
data class FcmWakeRecord(
    /** 受け口が起こされた時刻。 */
    override val receivedAtEpochMillis: Long,
    /** 起こしたもの。 */
    val source: WakeSource,
    /** 取りに行った結果。 */
    val result: WakeResult,
    /** ntfy が元メッセージを受け付けた時刻（poll_request の `time`、UNIX 秒、サーバの時計）。届かなければ null。 */
    val messageEpochSeconds: Long? = null,
    /** 届いたときの優先度。FCM 以外から起こされたときは null。 */
    val priority: FcmPriority? = null,
    /** 送られたときの優先度。FCM 以外から起こされたときは null。 */
    val originalPriority: FcmPriority? = null,
    /** FCM がメッセージを受け付けた時刻（エポックミリ秒）。FCM 以外から起こされたときは null。 */
    val fcmSentAtEpochMillis: Long? = null,
    /** 元メッセージが 1 回目の取得結果に無く、取り直したか。 */
    val refetched: Boolean = false,
    /** 元メッセージを取り直しても見つからなかったか。 */
    val triggerMessageMissing: Boolean = false,
    /** 元メッセージが既に受信処理へ渡し終えたものだったか。 */
    val triggerAlreadyDelivered: Boolean = false,
) : DeliveryRecord()

/** 受信処理へ渡したメッセージ 1 件。 */
@Serializable
@SerialName("message")
data class ReceivedMessageRecord(
    /** 受信処理へ渡した時刻。 */
    override val receivedAtEpochMillis: Long,
    /** 渡した経路。 */
    val route: DeliveryRoute,
    /** 受信処理の結果。 */
    val outcome: DeliveryOutcome,
    /** payload の id。復号に至らなかったときは null。 */
    val payloadId: String? = null,
    /** payload の改版番号（§4.3.1）。改版を持たない種別と、復号に至らなかったときは null。 */
    val revision: Int? = null,
    /** payload の種別名。復号に至らなかったときは null。 */
    val typeName: String? = null,
    /** 送信端末が送った時刻（エポックミリ秒）。復号に至らなかったときは null。 */
    val sentAtEpochMillis: Long? = null,
) : DeliveryRecord()

/** 受信処理の結果 [outcome] の種別。 */
fun deliveryOutcomeOf(outcome: ReceiveOutcome): DeliveryOutcome = when (outcome) {
    is ReceiveOutcome.Processed -> DeliveryOutcome.PROCESSED
    is ReceiveOutcome.Duplicate -> DeliveryOutcome.DUPLICATE
    is ReceiveOutcome.Expired -> DeliveryOutcome.EXPIRED
    is ReceiveOutcome.NotForMe -> DeliveryOutcome.NOT_FOR_ME
    is ReceiveOutcome.Ignored -> DeliveryOutcome.IGNORED
    ReceiveOutcome.Intercepted -> DeliveryOutcome.INTERCEPTED
    is ReceiveOutcome.Unreadable -> DeliveryOutcome.UNREADABLE
}

/** [route] から [receivedAtEpochMillis] に受信処理へ渡し、[outcome] になったメッセージの記録。 */
fun receivedMessageRecordOf(
    route: DeliveryRoute,
    receivedAtEpochMillis: Long,
    outcome: ReceiveOutcome,
): ReceivedMessageRecord = ReceivedMessageRecord(
    receivedAtEpochMillis = receivedAtEpochMillis,
    route = route,
    outcome = deliveryOutcomeOf(outcome),
    payloadId = outcome.payload?.id,
    revision = outcome.payload?.revision,
    typeName = outcome.payload?.typeName,
    sentAtEpochMillis = outcome.payload?.sentAtEpochMillis,
)

/** 取りに行った結果 [result] の種別。null は取得が想定外の例外で終わったことを表す。 */
fun wakeResultOf(result: PollCatchUpResult?): WakeResult = when (result) {
    null -> WakeResult.FAILED
    is PollCatchUpResult.Fetched -> WakeResult.FETCHED
    PollCatchUpResult.FetchFailed -> WakeResult.FETCH_FAILED
    PollCatchUpResult.CursorUnavailable -> WakeResult.CURSOR_UNAVAILABLE
    is PollCatchUpResult.CursorInitialized -> WakeResult.CURSOR_INITIALIZED
    PollCatchUpResult.NotConfigured -> WakeResult.NOT_CONFIGURED
    is PollCatchUpResult.StaleTopic -> WakeResult.STALE_TOPIC
}

/**
 * [source] に [receivedAtEpochMillis] に起こされ、[trigger] をきっかけに取りに行って [result] になった 1 回の記録。
 * 優先度と FCM が受け付けた時刻は、FCM に起こされたときだけ渡す。きっかけの topic と、結果が持つ topic は記録しない。
 */
fun fcmWakeRecordOf(
    receivedAtEpochMillis: Long,
    source: WakeSource,
    trigger: PollTrigger,
    result: PollCatchUpResult?,
    priority: FcmPriority? = null,
    originalPriority: FcmPriority? = null,
    fcmSentAtEpochMillis: Long? = null,
): FcmWakeRecord {
    val fetched = result as? PollCatchUpResult.Fetched
    return FcmWakeRecord(
        receivedAtEpochMillis = receivedAtEpochMillis,
        source = source,
        result = wakeResultOf(result),
        messageEpochSeconds = trigger.validMessageEpochSeconds,
        priority = priority,
        originalPriority = originalPriority,
        fcmSentAtEpochMillis = fcmSentAtEpochMillis,
        refetched = fetched?.refetched ?: false,
        triggerMessageMissing = fetched?.triggerMessageMissing ?: false,
        triggerAlreadyDelivered = fetched?.triggerAlreadyDelivered ?: false,
    )
}

/** 受信経路の計測の記録の置き場（§11）。 */
interface DeliveryRecordStore {

    /** [record] を追記する。戻った時点で書き終えている（ディスクへの同期はしない）。失敗したときは例外を投げる。 */
    suspend fun append(record: DeliveryRecord)

    /**
     * 保持期間内（受け取った時刻が [now] から保持期間を引いた時刻以降）の記録を、記録した順に返す。
     * 永続する実装は、保持期間を過ぎた記録・壊れた行・件数の上限を超えた古い記録を落として書き直す。
     * 読めなかったときは例外を投げる。
     */
    suspend fun loadRecent(now: Long): List<DeliveryRecord>
}

/**
 * 受信経路の計測を、[store] が返す置き場へ記録する（§3.2「受信経路の計測」）。記録できなかったとき（置き場を
 * 用意できなかったときを含む）はログに残して戻り、呼び出し側（受信処理・取得）を止めない。
 */
class DeliveryRecorder(
    private val store: () -> DeliveryRecordStore,
    private val log: Logger = Logger.withTag("DeliveryRecorder"),
) {

    /** [record] を記録する。失敗はログに残し、取り消し以外の例外を投げない。 */
    suspend fun record(record: DeliveryRecord) {
        try {
            store().append(record)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to record delivery (${failureForLog(error)})" }
        }
    }
}
