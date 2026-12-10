package to.sava.peranta.android

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import to.sava.peranta.platform.failureForLog
import to.sava.peranta.platform.topicForLog
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** FCM の購読・購読解除 1 回の完了を待つ時間。 */
internal val FCM_TASK_TIMEOUT: Duration = 10.seconds

/** すべての情報の消去で、Google 側の登録を手放す操作 1 回の完了を待つ時間。消去を長く待たせない。 */
internal val FCM_ERASE_TIMEOUT: Duration = 5.seconds

/** FCM の操作 1 回の終わり方。 */
internal enum class FcmTaskResult {

    /** 操作を終えた。 */
    COMPLETED,

    /**
     * 待つ時間のうちに終わらなかった。操作は FCM の中で続く。購読と解除は、FCM が通信できないとき操作を自分の
     * 待ち行列に残して再試行を続けるため、依頼は済んでいる。あとで失敗で終わったらログに残す。
     */
    PENDING,

    /** 失敗で終わった（例外で完了した、または始められなかった）。 */
    FAILED,
}

/** 購読の突き合わせが使う FCM の操作（§3.2「FCM 経由」）。 */
internal interface FcmOperations {

    /** Google Play 開発者サービスがあり、FCM を使えるか。無ければ FCM のどの操作も呼ばない。 */
    fun isAvailable(): Boolean

    /** FCM のトークンを自動で作って保つか（自動の初期化）を [enabled] にする。切り替えられたかを返す。 */
    fun setAutoInit(enabled: Boolean): Boolean

    /**
     * [topic] を購読し、[timeout] まで終わりを待つ。待つ時間のうちに終わらなかった（[FcmTaskResult.PENDING]）購読が
     * あとで失敗で終わったら、[onLateFailure] を呼ぶ。
     */
    suspend fun subscribe(topic: String, timeout: Duration, onLateFailure: suspend () -> Unit): FcmTaskResult

    /** [topic] の購読を解除し、[timeout] まで終わりを待つ。 */
    suspend fun unsubscribe(topic: String, timeout: Duration): FcmTaskResult

    /** FCM のトークンを消し、[timeout] まで終わりを待つ。 */
    suspend fun deleteToken(timeout: Duration): FcmTaskResult

    /** Firebase のインストール（トークンの元になる登録）を消し、[timeout] まで終わりを待つ。 */
    suspend fun deleteInstallation(timeout: Duration): FcmTaskResult
}

/**
 * 購読中の FCM topic の記録（§3.2「FCM 経由」・§11）。購読を依頼できたときに置き、解除できたときに消す。
 * 書き込みは戻った時点で書き終えている。読み書きに失敗したときは例外を投げる。
 */
internal interface FcmSubscriptionRecord {

    /** 購読中の FCM topic。無いとき・壊れているときは null。 */
    suspend fun load(): String?

    /** [topic] を購読中として置く。 */
    suspend fun save(topic: String)

    /** 購読中の記録を消す。 */
    suspend fun clear()
}

/** FCM の購読をどう変えるか（[fcmSubscriptionChange] の判断）。 */
internal sealed interface FcmSubscriptionChange {

    /** 購読を変えない。[topic] を購読し続ける。null なら何も購読しない。 */
    data class Keep(val topic: String?) : FcmSubscriptionChange

    /** [topic] を購読する。[replacing] があれば、先にその購読を解除する。 */
    data class Subscribe(val topic: String, val replacing: String?) : FcmSubscriptionChange

    /** [topic] の購読を解除する。 */
    data class Unsubscribe(val topic: String) : FcmSubscriptionChange
}

/**
 * あるべき topic（[desired]、設定から導く）と購読済みの topic（[subscribed]、記録）を突き合わせ、購読をどう変えるかを
 * 決める（§3.2「FCM 経由」）。
 */
internal fun fcmSubscriptionChange(desired: String?, subscribed: String?): FcmSubscriptionChange =
    when {
        desired == null -> subscribed?.let { FcmSubscriptionChange.Unsubscribe(it) } ?: FcmSubscriptionChange.Keep(null)
        desired == subscribed -> FcmSubscriptionChange.Keep(desired)
        else -> FcmSubscriptionChange.Subscribe(desired, replacing = subscribed)
    }

/**
 * FCM の購読を、設定から導くあるべき topic（[desiredTopic]）と記録（[record]）の突き合わせで揃える（§3.2「FCM 経由」）。
 * 突き合わせ・古い topic の解除・記録の消去・消去の前半は、この中の排他で 1 本ずつ行い、記録と FCM の購読が
 * 食い違わないようにする。受信を閉じたあと（[isClosed]）は突き合わせない。FCM を使えない端末
 * （[FcmOperations.isAvailable]）では、すべての情報の消去での自動の初期化の無効化とインストールの削除を除き、
 * FCM に触れない。
 *
 * @param initializeCursor 受信を設定した時点（購読を始めた時点を含む）としてカーソルを置く（今の受信 topic の
 *   カーソルが既にあれば残す）。
 * @param clearCursor カーソルを消す。消せなかったときはこの中でログに残して戻る。
 */
internal class FcmSubscriptionSync(
    private val operations: FcmOperations,
    private val record: FcmSubscriptionRecord,
    private val desiredTopic: () -> String?,
    private val isClosed: () -> Boolean,
    private val initializeCursor: suspend () -> Unit,
    private val clearCursor: suspend () -> Unit,
    private val log: Logger = Logger.withTag("FcmSubscription"),
) {

    private val mutex = Mutex()

    /**
     * あるべき topic と購読済みの記録を突き合わせ、違えば FCM の購読を揃える。何度呼んでも同じ状態に落ち着く。
     *
     * - 購読するとき: トークンの自動の初期化を有効にし、前の topic があれば購読を解除してから新しい topic を購読する。
     *   購読を終えた、または FCM の待ち行列に依頼できた（[FcmTaskResult.PENDING]）ら記録して、カーソルを置く。
     *   依頼した購読があとで失敗で終わったら、記録を消して次の突き合わせで購読し直させる（[forgetFailedSubscription]）。
     *   失敗で終わったら記録を変えない。前の topic の解除に失敗しても、新しい topic の購読へ進む（残った購読は、
     *   その topic で起こされたときに解除する）。
     * - 購読をやめるとき（あるべき topic が無い）: 購読を解除し、解除を終えた、または依頼できたら記録とカーソルを
     *   消す。終えたときは自動の初期化を無効に戻す。依頼できただけのときは、FCM が次の起動で待ち行列の操作を
     *   やり直せるよう、その回は有効のまま残す（次の突き合わせで無効に戻る）。トークンは消さない。
     * - 変えないとき: 購読中なら自動の初期化を有効に保ってカーソルを置く（既にあれば残す）。購読していなければ、
     *   自動の初期化を無効に戻し、カーソルを消す。
     *
     * 記録を読み書きできないときはログに残して戻り、次の契機でやり直す。
     */
    suspend fun reconcile() {
        mutex.withLock {
            if (isClosed()) {
                log.i { "receive closed; skipping fcm subscription sync" }
                return
            }
            if (!operations.isAvailable()) {
                log.i { "google play services unavailable; skipping fcm subscription sync" }
                return
            }
            val subscribed = loadRecord() ?: return
            when (val change = fcmSubscriptionChange(desiredTopic(), subscribed.topic)) {
                is FcmSubscriptionChange.Keep -> keep(change.topic)
                is FcmSubscriptionChange.Subscribe -> subscribe(change)
                is FcmSubscriptionChange.Unsubscribe -> stopSubscription(change.topic)
            }
        }
    }

    /**
     * FCM のトークンが新しくなったときに、購読済みの記録を消す。topic の購読はトークンに紐づくため、続く突き合わせで
     * 同じ topic でも購読し直させる。消せなかったときはログに残す。受信を閉じたあとは何もしない。
     */
    suspend fun forgetSubscription() {
        mutex.withLock {
            if (isClosed()) return
            clearRecord()
        }
    }

    /**
     * 今の受信 topic と違う topic（[topic]）で起こされたときに、その topic の FCM 購読を解除する。[topic] が
     * あるべき topic でないことを確かめ直してから解除する。解除を終えた、または依頼できたときに、購読済みの記録が
     * [topic] を指していれば記録を消して true を返す（呼び出し側は突き合わせをやり直し、今の受信 topic を購読させる）。
     */
    suspend fun unsubscribeStale(topic: String): Boolean =
        mutex.withLock {
            if (isClosed() || !operations.isAvailable()) return@withLock false
            if (topic == desiredTopic()) return@withLock false
            if (operations.unsubscribe(topic, FCM_TASK_TIMEOUT) == FcmTaskResult.FAILED) return@withLock false
            log.i { "fcm unsubscribe requested for stale topic=${topicForLog(topic)}" }
            loadRecord()?.topic == topic && clearRecord()
        }

    /**
     * すべての情報の消去の前半（§11）。購読済みの記録を読んでから消し、自動の初期化を無効に戻す。Google 側の登録を
     * 手放す後半（[releaseRemote]）のために、記録にあった topic を返す（読めなければ null）。受信を閉じた（受信と
     * 突き合わせが止まった）あとに呼ぶ。進行中の突き合わせがあれば、その終わりを待つ。自動の初期化は、FCM を使えない
     * 端末でも無効に戻す（端末内の切り替えで、通信しない）。
     */
    suspend fun eraseLocal(): String? =
        mutex.withLock {
            val topic = loadRecord()?.topic
            clearRecord()
            operations.setAutoInit(false)
            topic
        }

    /**
     * すべての情報の消去の後半（§11）。[topic] の購読の解除、トークンの削除、インストールの削除を、1 回ずつ
     * [FCM_ERASE_TIMEOUT] で区切って最善努力で行い、失敗しても続ける。購読の解除とトークンの削除は FCM を使えない
     * 端末では行わない。インストールの削除は Google Play 開発者サービスを介さないため、どの端末でも行う。
     */
    suspend fun releaseRemote(topic: String?) {
        if (operations.isAvailable()) {
            topic?.let { operations.unsubscribe(it, FCM_ERASE_TIMEOUT) }
            operations.deleteToken(FCM_ERASE_TIMEOUT)
        }
        operations.deleteInstallation(FCM_ERASE_TIMEOUT)
    }

    private suspend fun keep(topic: String?) {
        if (topic == null) {
            operations.setAutoInit(false)
            clearCursor()
            return
        }
        operations.setAutoInit(true)
        initializeCursor()
    }

    private suspend fun subscribe(change: FcmSubscriptionChange.Subscribe) {
        if (!operations.setAutoInit(true)) return
        change.replacing?.let { operations.unsubscribe(it, FCM_TASK_TIMEOUT) }
        val result = operations.subscribe(change.topic, FCM_TASK_TIMEOUT) { forgetFailedSubscription(change.topic) }
        when (result) {
            FcmTaskResult.FAILED -> return
            FcmTaskResult.COMPLETED -> log.i { "fcm subscribed: topic=${topicForLog(change.topic)}" }
            FcmTaskResult.PENDING -> log.i { "fcm subscription requested: topic=${topicForLog(change.topic)}" }
        }
        if (!saveRecord(change.topic)) return
        initializeCursor()
    }

    private suspend fun stopSubscription(topic: String) {
        val result = operations.unsubscribe(topic, FCM_TASK_TIMEOUT)
        if (result == FcmTaskResult.FAILED) return
        if (!clearRecord()) return
        log.i { "fcm unsubscribe ${if (result == FcmTaskResult.COMPLETED) "done" else "requested"}: topic=${topicForLog(topic)}" }
        clearCursor()
        if (result == FcmTaskResult.COMPLETED) operations.setAutoInit(false)
    }

    /**
     * 依頼済みとして記録した [topic] の購読が、あとで失敗で終わったときに呼ぶ。記録がまだ [topic] を指していれば消し、
     * 次の突き合わせで購読し直させる。受信を閉じたあとは何もしない。
     */
    private suspend fun forgetFailedSubscription(topic: String) {
        mutex.withLock {
            if (isClosed()) return
            if (loadRecord()?.topic != topic) return
            log.w { "fcm subscription failed after being requested: topic=${topicForLog(topic)}; forgetting the record" }
            clearRecord()
        }
    }

    /** 読めた記録。[topic] は購読中の topic で、無ければ null。 */
    private class LoadedRecord(val topic: String?)

    /** 記録を読む。読めなかったときはログに残して null を返す。 */
    private suspend fun loadRecord(): LoadedRecord? =
        try {
            LoadedRecord(record.load())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to load fcm subscription record (${failureForLog(error)})" }
            null
        }

    /** [topic] を記録する。書けたかを返し、書けなかったときはログに残す。 */
    private suspend fun saveRecord(topic: String): Boolean = writeRecord("save") { record.save(topic) }

    /** 記録を消す。消せたかを返し、消せなかったときはログに残す。 */
    private suspend fun clearRecord(): Boolean = writeRecord("clear") { record.clear() }

    private suspend fun writeRecord(what: String, write: suspend () -> Unit): Boolean =
        try {
            write()
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to $what fcm subscription record (${failureForLog(error)})" }
            false
        }
}
