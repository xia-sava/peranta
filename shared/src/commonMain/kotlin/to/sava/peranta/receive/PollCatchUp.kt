package to.sava.peranta.receive

import co.touchlab.kermit.Logger
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.net.NtfyEvent
import to.sava.peranta.net.NtfyHistoryException
import to.sava.peranta.platform.failureForLog
import to.sava.peranta.platform.topicForLog
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * 元メッセージが取得結果に無かったとき、取り直すまでに待つ時間（§3.2「FCM 経由」）。
 * ntfy は FCM への送信をキャッシュへの書き込みより先に出すことがあり、起こされた直後には元メッセージがまだ無いことがある。
 */
internal val POLL_REFETCH_DELAY: Duration = 1.seconds

/**
 * 1 回の履歴取得を打ち切る時間（§3.2「FCM 経由」）。取得の間は呼び出しの排他を握るため、応答しない取得で
 * 後続の呼び出しを止め続けない。
 */
internal val POLL_FETCH_TIMEOUT: Duration = 8.seconds

/** 受信処理へ渡し終えた ntfy のメッセージ id を覚えておく件数の上限。超えたら古いものから忘れる。 */
internal const val POLL_DELIVERED_ID_CAPACITY = 1000

/** ntfy のメッセージ id の形（英数字 12 文字）。 */
private val NTFY_MESSAGE_ID = Regex("^[A-Za-z0-9]{12}$")

/** 形の合わない値の代わりにログへ出す文字列。 */
private const val MALFORMED_LABEL = "malformed"

/** [value] が ntfy のメッセージ id の形（英数字 12 文字）をしているか。 */
internal fun isNtfyMessageId(value: String): Boolean = NTFY_MESSAGE_ID.matches(value)

/**
 * FCM の poll_request が運ぶ、取りに行くきっかけ（§3.2「FCM 経由」）。どの値も届かないことがある。
 * 届かなかった値と、届いても解釈できなかった値（数でない時刻など）には null を渡す。
 * topic は完全な値をログへ出さないため（§11）、[toString] では末尾だけを残す。
 */
data class PollTrigger(
    /** 受信 topic（poll_request の `topic`）。 */
    val topic: String? = null,
    /** 元メッセージを ntfy が受け付けた時刻（poll_request の `time`、UNIX 秒）。サーバの時計による。0 以下は無いものとして扱う。 */
    val messageEpochSeconds: Long? = null,
    /** 元メッセージの id（poll_request の `poll_id`）。ntfy のメッセージ id の形でなければ、無いものとして扱う。 */
    val messageId: String? = null,
) {
    /** ntfy のメッセージ id の形をした [messageId]。形が合わなければ null。 */
    internal val validMessageId: String? get() = messageId?.takeIf(::isNtfyMessageId)

    /** 正の [messageEpochSeconds]。0 以下なら null。 */
    internal val validMessageEpochSeconds: Long? get() = messageEpochSeconds?.takeIf { it > 0 }

    override fun toString(): String =
        "PollTrigger(topic=${topic?.let(::topicForLog)}, messageEpochSeconds=$messageEpochSeconds, " +
            "messageId=${messageId?.let { validMessageId ?: MALFORMED_LABEL }})"
}

/** 取りに行って受け取ったイベント 1 件の扱い。 */
sealed interface PolledEventResult {

    /** ntfy のメッセージ id。 */
    val messageId: String

    /** 受信処理へ渡し、[outcome] の結果になった。 */
    data class Handled(override val messageId: String, val outcome: ReceiveOutcome) : PolledEventResult

    /** 受信処理が例外で終わった。[failure] は例外の種別名（[failureForLog]）。 */
    data class Failed(override val messageId: String, val failure: String) : PolledEventResult
}

/** [PollCatchUp.catchUp] の結果。 */
sealed interface PollCatchUpResult {

    /** 受信 topic が未設定のため、何もしなかった。 */
    data object NotConfigured : PollCatchUpResult

    /**
     * きっかけの topic が今の受信 topic と違うため、取りに行かなかった。[topic] はきっかけの topic で、
     * 呼び出し側はこの topic の FCM 購読を解除する。
     */
    data class StaleTopic(val topic: String) : PollCatchUpResult {
        override fun toString(): String = "StaleTopic(topic=${topicForLog(topic)})"
    }

    /**
     * カーソルもきっかけの時刻も無いため、取りに行かずに今の時刻を [cursor] として置いた。
     * [saved] は保存できたか。保存できなければ、次も同じくカーソルが無いものとして扱われる。
     */
    data class CursorInitialized(val cursor: PollCursor, val saved: Boolean) : PollCatchUpResult

    /**
     * カーソルを読めず（I/O の失敗）、きっかけの時刻も無いため、取りに行かなかった。読めないカーソルを
     * 上書きしないよう、カーソルも置いていない。呼び出し側がやり直す。
     */
    data object CursorUnavailable : PollCatchUpResult

    /**
     * 取得（取り直しを含む）に失敗した、または [POLL_FETCH_TIMEOUT] で打ち切った。何も処理しておらず、
     * カーソルも動かしていない。呼び出し側がやり直す。
     */
    data object FetchFailed : PollCatchUpResult

    /** 取得したイベントのうち、受信処理へ渡し終えていなかったものをすべて渡した。 */
    data class Fetched(
        /** 取りに行った位置（ntfy の `since` に渡した値）。 */
        val since: String,
        /** 元メッセージが 1 回目の取得結果に無く、取り直したか。 */
        val refetched: Boolean,
        /** 元メッセージが、既に受信処理へ渡し終えたもの（またはカーソルのメッセージ）だったか。このときは取り直さない。 */
        val triggerAlreadyDelivered: Boolean,
        /** 元メッセージを取り直しても見つからなかったか。元メッセージの id が無い・既に渡し終えていたときは false。 */
        val triggerMessageMissing: Boolean,
        /** 受信処理へ渡したイベントの扱い。渡した順に並ぶ。既に渡し終えていたイベントは含まない。 */
        val events: List<PolledEventResult>,
    ) : PollCatchUpResult
}

/**
 * FCM で起こされたときに、受信 topic のメッセージを ntfy へ取りに行き、受信処理へ渡す（§3.2「FCM 経由」）。
 *
 * 取りに行く位置は [cursorStore] のカーソルとし、無ければきっかけの時刻とする。時刻のカーソルは端末の時計で
 * 置くので、サーバの時計によるきっかけの時刻がそれより前なら、きっかけの時刻から取る。保持分すべて（`since=all`）は
 * 取らない。受信処理済みの状態同期のコマンドを再び実行してしまうため（§3.2）。
 *
 * 受信処理へ渡し終えたメッセージの id をプロセスの中で覚えておき（[POLL_DELIVERED_ID_CAPACITY] 件まで）、
 * 同じメッセージを再び渡さない。ntfy は `since=<id>` でも同じ秒に受け付けた他のメッセージを返すため。
 * 元メッセージを既に渡し終えていれば、取り直さない。
 *
 * 全件を受信処理へ渡し終えたら、最後に受け取ったメッセージの id をカーソルとして保存する。個々の受信処理の
 * 失敗ではカーソルを止めない。1 通の失敗で後続を取りに行けなくなるのを避けるため。
 * 時刻から取りに行って id を持つメッセージを受け取らなかったときは、その時刻をカーソルとして保存する。
 * 元メッセージがまだキャッシュに無かったときに、次のきっかけが自分の（より新しい）時刻から取りに行って
 * 元メッセージを取りこぼさないため。カーソルを読めなかった（I/O の失敗）ときは、カーソルを上書きしない。
 * 保存値の形が合わない（id が ntfy のメッセージ id の形でない、時刻が正でない）カーソルは、無いものとして扱う。
 * ntfy が `since` を拒んだ（HTTP 400）ときは、きっかけの時刻があればそこから取り直し、取得できたら新しい位置で
 * カーソルを置き換える。取り直せないときは、カーソルを残す。
 *
 * 呼び出しは内部の排他で直列化する。FCM の受け口とやり直しの仕組みから同時に呼ばれても、古い取得の結果で
 * カーソルを戻さないため。この排他は取得と待ちの間も握る。[receiveTopic] と [cursorStore] はこの排他の中で
 * 呼ばれる。受け取ったイベントの渡し先（[handleEvent]、または [catchUp] に渡したもの）も、この排他の中で呼ばれる。
 * 呼び出し側は渡し先の中でだけ自分の受信の排他を取り、その排他を握ったまま [catchUp]・[initializeCursor]・
 * [clearCursor] を呼ばない（取得の間ずっと受信を止めるうえ、渡し先が同じ排他を待って止まる）。渡し先の中から
 * [catchUp] などを呼んではならない（この排他は再入できない）。
 *
 * @param fetchHistory 受信 topic の履歴を `since` から取得する（[to.sava.peranta.net.NtfyClient.fetchHistory]）。
 * @param receiveTopic 今の受信 topic を返す。未設定なら null。
 * @param handleEvent 受信イベント 1 件を処理する（[ReceivePipeline.handleEvent]）。[catchUp] に渡し先を添えなかった
 *   ときの渡し先。
 * @param now 今の時刻（エポックミリ秒）。カーソルを置くときに UNIX 秒へ直して使う。
 */
class PollCatchUp(
    private val fetchHistory: suspend (topic: String, since: String) -> List<NtfyEvent>,
    private val cursorStore: PollCursorStore,
    private val receiveTopic: suspend () -> String?,
    private val handleEvent: suspend (NtfyEvent) -> ReceiveOutcome,
    private val log: Logger = Logger.withTag("PollCatchUp"),
    private val now: () -> Long = ::nowEpochMillis,
) {

    private val mutex = Mutex()

    /** 受信処理へ渡し終えた ntfy のメッセージ id。古いものから並ぶ。[mutex] の中でだけ触る。 */
    private val deliveredIds = LinkedHashSet<String>()

    /**
     * [trigger] をきっかけに受信 topic のメッセージを取りに行き、受信処理へ渡す。受け取ったイベントは 1 件ずつ
     * [handle] へ渡す。既定はコンストラクタの [handleEvent]。
     */
    suspend fun catchUp(
        trigger: PollTrigger,
        handle: suspend (NtfyEvent) -> ReceiveOutcome = handleEvent,
    ): PollCatchUpResult = mutex.withLock { catchUpLocked(trigger, handle) }

    /**
     * 受信を設定した時点（受信 topic の購読を始めた時点を含む）として、今の時刻をカーソルに置く。今の受信 topic の
     * カーソルが既にあれば、それを残す。購読し直すたびに位置を進めると、その間に届いたメッセージを取りこぼすため。
     * 置いた、または残したカーソルを返す。受信 topic が未設定のとき、カーソルを読めなかった（I/O の失敗）とき、
     * 置いたカーソルを保存できなかったときは null を返す。読めなかったカーソルは上書きしない。
     */
    suspend fun initializeCursor(): PollCursor? = mutex.withLock {
        val topic = receiveTopic() ?: return@withLock null
        when (val stored = loadCursor(topic)) {
            StoredCursor.Unreadable -> null
            is StoredCursor.Readable -> stored.cursor ?: nowCursor(topic).takeIf { saveCursor(it) }
        }
    }

    /**
     * 保存したカーソルを消す（取りに行ける設定が無くなったとき（FCM の購読をやめたときを含む）、すべての情報の消去）。
     * 進行中の [catchUp] が終わってから消す。消せなかったときは例外をそのまま投げる。
     */
    suspend fun clearCursor() {
        mutex.withLock { cursorStore.clear() }
    }

    private suspend fun catchUpLocked(
        trigger: PollTrigger,
        handle: suspend (NtfyEvent) -> ReceiveOutcome,
    ): PollCatchUpResult {
        val topic = receiveTopic() ?: run {
            log.i { "poll skipped: receive topic not configured" }
            return PollCatchUpResult.NotConfigured
        }
        trigger.topic?.takeIf { it != topic }?.let { stale ->
            log.i { "poll skipped: stale topic=${topicForLog(stale)}" }
            return PollCatchUpResult.StaleTopic(stale)
        }
        val stored = loadCursor(topic)
        val cursor = (stored as? StoredCursor.Readable)?.cursor
        val triggerTime = trigger.validMessageEpochSeconds?.let { PollCursor.FromTime(topic, it) }
        val start = startOf(cursor, triggerTime) ?: return when (stored) {
            StoredCursor.Unreadable -> {
                log.w { "poll skipped: cursor unreadable and trigger has no time" }
                PollCatchUpResult.CursorUnavailable
            }

            is StoredCursor.Readable -> initializeAtNow(topic)
        }
        val messageId = trigger.validMessageId
        val alreadyDelivered = messageId != null &&
            (messageId in deliveredIds || (cursor as? PollCursor.AfterMessage)?.messageId == messageId)
        val refetchFor = messageId?.takeUnless { alreadyDelivered }
        log.i {
            "poll started: topic=${topicForLog(topic)} since=${start.since} " +
                "messageId=$messageId alreadyDelivered=$alreadyDelivered"
        }

        val fetched = fetchFrom(topic, start, cursor, triggerTime, refetchFor) ?: return PollCatchUpResult.FetchFailed
        // 渡し終えたかは 1 件ずつ渡す直前に確かめる（直前に渡した id も既知になる）。
        val results = fetched.events.mapNotNull { event ->
            if (event.id in deliveredIds) null else handleOne(event, handle)
        }
        val remaining = cursor.takeUnless { fetched.cursorRejected }
        val next = fetched.events.lastOrNull { it.id.isNotBlank() }?.let { PollCursor.AfterMessage(topic, it.id) }
            ?: fetched.position.takeIf { it is PollCursor.FromTime && it != remaining }
        if (stored is StoredCursor.Readable) next?.let { saveCursor(it) }
        val missing = refetchFor != null && fetched.events.none { it.id == refetchFor }
        log.i {
            "poll finished: topic=${topicForLog(topic)} fetched=${fetched.events.size} handled=${results.size} " +
                "failed=${results.count { it is PolledEventResult.Failed }} refetched=${fetched.refetched} missing=$missing"
        }
        return PollCatchUpResult.Fetched(
            since = fetched.position.since,
            refetched = fetched.refetched,
            triggerAlreadyDelivered = alreadyDelivered,
            triggerMessageMissing = missing,
            events = results,
        )
    }

    /**
     * 取りに行く位置。id のカーソルはそのまま使う。時刻のカーソルは、きっかけの時刻がそれより前ならきっかけの
     * 時刻にする（カーソルは端末の時計、きっかけの時刻はサーバの時計によるため）。カーソルが無ければきっかけの
     * 時刻とし、どちらも無ければ null。
     */
    private fun startOf(cursor: PollCursor?, triggerTime: PollCursor.FromTime?): PollCursor? =
        when (cursor) {
            is PollCursor.AfterMessage -> cursor
            is PollCursor.FromTime -> triggerTime?.takeIf { it.epochSeconds < cursor.epochSeconds } ?: cursor
            null -> triggerTime
        }

    /**
     * 取りに行った位置（[position]）、取得したイベント（[events]）、元メッセージが無く取り直したか（[refetched]）、
     * カーソルの位置を ntfy に拒まれ、別の位置から取得したか（[cursorRejected]）。拒まれたカーソルは、取得後の保存で
     * 新しい位置に置き換わる。
     */
    private class FetchedEvents(
        val position: PollCursor,
        val events: List<NtfyEvent>,
        val refetched: Boolean,
        val cursorRejected: Boolean,
    )

    /** [start] から取得する。`since` を拒まれたら [fetchAfterRejection] へ回す。取得できなければ null。 */
    private suspend fun fetchFrom(
        topic: String,
        start: PollCursor,
        cursor: PollCursor?,
        triggerTime: PollCursor.FromTime?,
        refetchFor: String?,
    ): FetchedEvents? =
        when (val attempt = fetch(topic, start.since, refetchFor)) {
            is FetchAttempt.Success -> FetchedEvents(start, attempt.events, attempt.refetched, cursorRejected = false)
            FetchAttempt.Failed -> null
            FetchAttempt.Rejected -> fetchAfterRejection(topic, start, cursor, triggerTime, refetchFor)
        }

    /**
     * ntfy が [start] の `since` を拒んだ（HTTP 400）あとの取得。きっかけの時刻があって [start] と違えば、そこから
     * 取り直す。カーソルはここでは触らない。取り直せない・取り直しも失敗したときは null を返し、カーソルは残る。
     */
    private suspend fun fetchAfterRejection(
        topic: String,
        start: PollCursor,
        cursor: PollCursor?,
        triggerTime: PollCursor.FromTime?,
        refetchFor: String?,
    ): FetchedEvents? {
        log.w { "poll since rejected: topic=${topicForLog(topic)} since=${start.since}" }
        val fallback = triggerTime?.takeIf { it != start } ?: return null
        val attempt = fetch(topic, fallback.since, refetchFor) as? FetchAttempt.Success ?: return null
        return FetchedEvents(fallback, attempt.events, attempt.refetched, cursorRejected = start == cursor)
    }

    /** 1 回の取得（取り直しを含む）の結果。 */
    private sealed interface FetchAttempt {

        /** 取得できた。 */
        class Success(val events: List<NtfyEvent>, val refetched: Boolean) : FetchAttempt

        /** ntfy が `since` を拒んだ（HTTP 400）。 */
        data object Rejected : FetchAttempt

        /** 取得に失敗した、または打ち切った。 */
        data object Failed : FetchAttempt
    }

    /**
     * [topic] の履歴を [since] から取得する。[refetchFor] があって 1 回目の結果に無ければ、[POLL_REFETCH_DELAY] 待って
     * 同じ [since] で 1 回だけ取り直す（[mergeRefetched]）。各取得は [POLL_FETCH_TIMEOUT] で打ち切る。
     */
    private suspend fun fetch(topic: String, since: String, refetchFor: String?): FetchAttempt {
        try {
            val first = fetchWithinTimeout(topic, since) ?: return timedOut(topic)
            if (refetchFor == null || first.any { it.id == refetchFor }) {
                return FetchAttempt.Success(first, refetched = false)
            }
            log.d { "poll refetching: messageId=$refetchFor not found yet" }
            delay(POLL_REFETCH_DELAY)
            val second = fetchWithinTimeout(topic, since) ?: return timedOut(topic)
            return FetchAttempt.Success(mergeRefetched(first, second), refetched = true)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: NtfyHistoryException) {
            if (error.status == HttpStatusCode.BadRequest.value) return FetchAttempt.Rejected
            log.w { "poll fetch failed: topic=${topicForLog(topic)} (${failureForLog(error)})" }
            return FetchAttempt.Failed
        } catch (error: Exception) {
            // 例外そのものは流さない。ktor の例外メッセージには接続先 URL（＝完全な topic）が載る（§11）。
            log.w { "poll fetch failed: topic=${topicForLog(topic)} (${failureForLog(error)})" }
            return FetchAttempt.Failed
        }
    }

    private suspend fun fetchWithinTimeout(topic: String, since: String): List<NtfyEvent>? =
        withTimeoutOrNull(POLL_FETCH_TIMEOUT) { fetchHistory(topic, since) }

    private fun timedOut(topic: String): FetchAttempt {
        log.w { "poll fetch timed out after $POLL_FETCH_TIMEOUT: topic=${topicForLog(topic)}" }
        return FetchAttempt.Failed
    }

    /**
     * 取り直しの結果 [second]（時刻順）を主にし、1 回目の結果 [first] にだけあったイベント（取り直すまでに
     * 保持から落ちた古いもの）を前に足す。id を持たないイベントは見分けられないため、[second] のものだけを使う。
     */
    private fun mergeRefetched(first: List<NtfyEvent>, second: List<NtfyEvent>): List<NtfyEvent> {
        val secondIds = second.mapTo(HashSet()) { it.id }
        return first.filter { it.id.isNotBlank() && it.id !in secondIds } + second
    }

    /**
     * [event] を [handle] で受信処理へ渡し、渡し終えたら id を覚える。失敗したらログに残し、失敗として返す
     * （id は覚えない）。
     */
    private suspend fun handleOne(event: NtfyEvent, handle: suspend (NtfyEvent) -> ReceiveOutcome): PolledEventResult =
        try {
            PolledEventResult.Handled(event.id, handle(event)).also { rememberDelivered(event.id) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to handle polled event id=${event.id} (${failureForLog(error)})" }
            PolledEventResult.Failed(event.id, failureForLog(error))
        }

    /** 渡し終えた [messageId] を覚える。上限を超えたら最も古いものを忘れる。id を持たないものは覚えない。 */
    private fun rememberDelivered(messageId: String) {
        if (messageId.isBlank() || !deliveredIds.add(messageId)) return
        if (deliveredIds.size > POLL_DELIVERED_ID_CAPACITY) deliveredIds.remove(deliveredIds.first())
    }

    /** 保存したカーソルの読み込み結果。 */
    private sealed interface StoredCursor {

        /** 読めた。今の受信 topic のカーソルが無ければ [cursor] は null。 */
        data class Readable(val cursor: PollCursor?) : StoredCursor

        /** 読めなかった（I/O の失敗）。保存値を上書きしない。 */
        data object Unreadable : StoredCursor
    }

    /**
     * [topic] のカーソルを読む。別の topic のカーソルと、形の合わないカーソル（[isWellFormed]）は無いものとして扱う。
     * 保存側が形を確かめなかった値も、ここで弾く。
     */
    private suspend fun loadCursor(topic: String): StoredCursor =
        try {
            StoredCursor.Readable(cursorStore.load()?.takeIf { it.topic == topic && it.isWellFormed() })
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to load poll cursor (${failureForLog(error)})" }
            StoredCursor.Unreadable
        }

    /** id が ntfy のメッセージ id の形をしているか、時刻が正か。 */
    private fun PollCursor.isWellFormed(): Boolean = when (this) {
        is PollCursor.AfterMessage -> isNtfyMessageId(messageId)
        is PollCursor.FromTime -> epochSeconds > 0
    }

    private fun nowCursor(topic: String): PollCursor.FromTime =
        PollCursor.FromTime(topic, now().milliseconds.inWholeSeconds)

    /** 今の時刻を [topic] のカーソルとして置く。 */
    private suspend fun initializeAtNow(topic: String): PollCatchUpResult.CursorInitialized {
        val cursor = nowCursor(topic)
        val saved = saveCursor(cursor)
        log.i { "poll cursor placed at now: topic=${topicForLog(topic)} since=${cursor.since} saved=$saved" }
        return PollCatchUpResult.CursorInitialized(cursor, saved)
    }

    /**
     * [cursor] を保存し、保存できたかを返す。保存できなかったときはログに残して続ける。次に取りに行くときは
     * 古いカーソルから取り直し、既に処理したものは受信処理の重複の排除（§3.4）で捨てられる。
     */
    private suspend fun saveCursor(cursor: PollCursor): Boolean =
        try {
            cursorStore.save(cursor)
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to save poll cursor (${failureForLog(error)})" }
            false
        }
}
