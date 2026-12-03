package to.sava.peranta.receive

import to.sava.peranta.model.NotificationPayload
import to.sava.peranta.model.Payload
import to.sava.peranta.model.SmsPayload
import to.sava.peranta.timeline.ErrorKind

/**
 * 受信イベント 1 件を [ReceivePipeline.handleEvent] が処理した結果。どの経路から届いたものがどう扱われたかを
 * 数えるのに使う。本文やタイトルは持たない（§11）。
 */
sealed interface ReceiveOutcome {

    /** 復号できた payload の要約。復号に至らなかった結果（[Intercepted] と [Unreadable]）では null。 */
    val payload: ReceivedPayloadSummary?

    /**
     * 初めて届いたものとして処理した。タイムラインへの記録、コマンドの実行（失敗も含む）、コマンドへの応答の
     * 受け渡しがこれに当たる。改版（§4.3.1）の入れ替わりで、既に載っている新しい改版を守って古い改版を
     * 捨てたときもこれに含める。
     */
    data class Processed(override val payload: ReceivedPayloadSummary) : ReceiveOutcome

    /** 既に処理したものとして捨てた（§3.4「重複の排除」）。 */
    data class Duplicate(override val payload: ReceivedPayloadSummary) : ReceiveOutcome

    /** 失効していたため捨てた（§3.4）。 */
    data class Expired(override val payload: ReceivedPayloadSummary) : ReceiveOutcome

    /** 自端末宛てでも全端末宛てでもないため捨てた。 */
    data class NotForMe(override val payload: ReceivedPayloadSummary) : ReceiveOutcome

    /**
     * この端末が扱わないため何もしなかった。タイムラインに載せない種別（presence など）と、コマンドを
     * 実行しない端末に届いたコマンドがこれに当たる。
     */
    data class Ignored(override val payload: ReceivedPayloadSummary) : ReceiveOutcome

    /** Envelope を解釈する前の生メッセージの検査で取り除いた（自己疎通テストのマーカー等）。 */
    data object Intercepted : ReceiveOutcome {
        override val payload: ReceivedPayloadSummary? = null
    }

    /**
     * Envelope を解析できない・復号できない・種別を知らないため処理できなかった。[errorKind] はそのエラーの種別で、
     * タイムラインへの追記は時間枠で抑えられることがある（§10.1）。
     */
    data class Unreadable(val errorKind: ErrorKind) : ReceiveOutcome {
        override val payload: ReceivedPayloadSummary? = null
    }
}

/** 復号できた payload の要約（[ReceiveOutcome.payload]）。 */
data class ReceivedPayloadSummary(
    /** payload の id。 */
    val id: String,
    /** payload の種別名（[Payload] の具象クラスの名前）。 */
    val typeName: String,
    /** 送信端末が送った時刻（エポックミリ秒）。 */
    val sentAtEpochMillis: Long,
    /** 改版番号（§4.3.1）。改版を持つ種別（通知・SMS）だけが持ち、他の種別では null。 */
    val revision: Int?,
)

/** この payload の要約。 */
internal fun Payload.toSummary(): ReceivedPayloadSummary = ReceivedPayloadSummary(
    id = id,
    typeName = this::class.simpleName.orEmpty(),
    sentAtEpochMillis = sentAtEpochMillis,
    revision = when (this) {
        is NotificationPayload -> revision
        is SmsPayload -> revision
        else -> null
    },
)
