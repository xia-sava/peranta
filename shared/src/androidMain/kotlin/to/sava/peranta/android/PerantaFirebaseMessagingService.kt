package to.sava.peranta.android

import co.touchlab.kermit.Logger
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.platform.topicForLog
import to.sava.peranta.receive.FcmPriority
import to.sava.peranta.receive.PollTrigger

/** ntfy が FCM で送るメッセージの data のうち、メッセージの種類を表すキー。 */
private const val DATA_EVENT = "event"

/** ntfy が FCM で送るメッセージの data のうち、元メッセージの topic のキー。 */
private const val DATA_TOPIC = "topic"

/** ntfy が FCM で送るメッセージの data のうち、元メッセージを受け付けた時刻（UNIX 秒）のキー。 */
private const val DATA_TIME = "time"

/** ntfy が FCM で送る `poll_request` の data のうち、元メッセージの id のキー。 */
private const val DATA_POLL_ID = "poll_id"

/** 本文を持たず、取りに来させるためのメッセージ（deny-all の topic で ntfy が送る）。 */
private const val EVENT_POLL_REQUEST = "poll_request"

/** 本文を載せたメッセージ（匿名で読める topic で ntfy が送る）。本文は使わず、取りに行くきっかけにだけ使う。 */
private const val EVENT_MESSAGE = "message"

/**
 * ntfy が FCM で送ったメッセージの [data] から、取りに行くきっかけを組む（§3.2「FCM 経由」）。
 * `event` が `poll_request` か `message` でなければ null（取りに行かない）。
 * topic が空なら無いものとし、時刻が UNIX 秒の数として読めなければ null とする。元メッセージの id は `poll_id` だけから
 * 取り、無ければ null とする（`id` は FCM へ送ったメッセージ自身の id）。値の形の検査は [PollTrigger] に任せる。
 */
internal fun pollTriggerOf(data: Map<String, String>): PollTrigger? =
    data[DATA_EVENT]
        ?.takeIf { it == EVENT_POLL_REQUEST || it == EVENT_MESSAGE }
        ?.let {
            PollTrigger(
                topic = data[DATA_TOPIC]?.takeIf { topic -> topic.isNotBlank() },
                messageEpochSeconds = data[DATA_TIME]?.toLongOrNull(),
                messageId = data[DATA_POLL_ID],
            )
        }

/** FCM の優先度（[RemoteMessage.getPriority] などの値）の種別。high・normal 以外は [FcmPriority.UNKNOWN]。 */
internal fun fcmPriorityOf(priority: Int): FcmPriority = when (priority) {
    RemoteMessage.PRIORITY_HIGH -> FcmPriority.HIGH
    RemoteMessage.PRIORITY_NORMAL -> FcmPriority.NORMAL
    else -> FcmPriority.UNKNOWN
}

/** FCM の優先度（[RemoteMessage.getPriority] などの値）をログに出す名前。 */
internal fun fcmPriorityLabel(priority: Int): String = fcmPriorityOf(priority).name.lowercase()

/**
 * FCM のメッセージが届いたときの配送の情報（§3.2「FCM 経由」）。high で送ったメッセージが normal に引き下げられて
 * 届くこと（Doze 中に待たされる原因になる）を観測するために、ログと受信経路の計測（[wakeRecordOf]）に残す。
 */
data class FcmDelivery(
    /** 届いたときの優先度（[RemoteMessage.getPriority]）。 */
    val priority: Int,
    /** 送られたときの優先度（[RemoteMessage.getOriginalPriority]）。 */
    val originalPriority: Int,
    /** FCM がメッセージを受け付けた時刻（エポックミリ秒、[RemoteMessage.getSentTime]）。 */
    val sentAtEpochMillis: Long,
    /** この端末が受け取った時刻（エポックミリ秒、端末の時計）。 */
    val receivedAtEpochMillis: Long,
) {
    override fun toString(): String =
        "FcmDelivery(priority=${fcmPriorityLabel(priority)}, originalPriority=${fcmPriorityLabel(originalPriority)}, " +
            "sentAt=$sentAtEpochMillis, receivedAt=$receivedAtEpochMillis, " +
            "latencyMillis=${receivedAtEpochMillis - sentAtEpochMillis})"
}

/**
 * FCM の受け口（§3.2「FCM 経由」）。ntfy が受信 topic への publish ごとに同じ名前の FCM topic へ送る `poll_request` で
 * 起こされ、受信 topic を ntfy へ取りに行く（[PerantaFcm.handleWake]）。
 *
 * どの通知も FCM の受け口の作業スレッドで呼ばれるため、プロセスの寿命のスコープで始めた処理の終わりをここで
 * 区切って待つ（[RECEIVER_WAIT]）。待つ間は FCM がサービスを生かしておく。
 */
class PerantaFirebaseMessagingService : FirebaseMessagingService() {

    private val log = Logger.withTag("FcmReceiver")

    override fun onMessageReceived(message: RemoteMessage) {
        val delivery = FcmDelivery(
            priority = message.priority,
            originalPriority = message.originalPriority,
            sentAtEpochMillis = message.sentTime,
            receivedAtEpochMillis = nowEpochMillis(),
        )
        val data = message.data
        val trigger = pollTriggerOf(data) ?: run {
            // data は丸ごと出さない。topic を完全な形で含む（§11）。
            log.i { "fcm message ignored: event=${data[DATA_EVENT]} topic=${data[DATA_TOPIC]?.let(::topicForLog)} $delivery" }
            return
        }
        log.i { "fcm message received: event=${data[DATA_EVENT]} $trigger $delivery" }
        runBlocking { PerantaFcm.handleWake(applicationContext, trigger, delivery) }
    }

    /**
     * FCM がこの端末宛てのメッセージを配りきれずに捨てた（端末が長く繋がらなかった等）。捨てられた分のきっかけは
     * 分からないため、やり直しの仕事を予約してカーソルから取りに行く。
     */
    override fun onDeletedMessages() {
        log.w { "fcm messages deleted on server; scheduling catch-up work" }
        runBlocking { PerantaFcm.scheduleCatchUpWork(applicationContext) }
    }

    /**
     * FCM のトークンが新しくなった。topic の購読はトークンに紐づくため、購読済みの記録を消してから突き合わせ、
     * 同じ topic でも購読し直す（[PerantaFcm.onTokenRefreshed]）。トークンはログに出さない。
     * インストール ID による登録（firebase_messaging_installation_id_enabled）を有効にしない構成では、トークンの
     * 変化はこの呼び出しで知らされる（後継の onRegistered は、その登録を有効にしたときにだけ呼ばれる）。
     */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        log.i { "fcm token refreshed; re-subscribing" }
        runBlocking { PerantaFcm.onTokenRefreshed(applicationContext) }
    }
}
