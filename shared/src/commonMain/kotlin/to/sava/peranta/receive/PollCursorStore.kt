package to.sava.peranta.receive

import to.sava.peranta.platform.topicForLog

/**
 * FCM で起こされたときに ntfy へ取りに行く位置（§3.2「FCM 経由」）。[topic] は受信 topic で、今の受信 topic と
 * 違うカーソルは無いものとして扱う。位置がメッセージの id か時刻かを型で持ち、値の形から推測しない。
 * topic は完全な値をログへ出さないため（§11）、`toString` では末尾だけを残す。
 */
sealed interface PollCursor {

    /** 受信 topic。 */
    val topic: String

    /** ntfy の履歴取得の `since` に渡す値。 */
    val since: String

    /**
     * [messageId] のメッセージより後を取りに行く位置。ntfy はそのメッセージを除き、同じ秒に受け付けた
     * 他のメッセージも返す。
     */
    data class AfterMessage(override val topic: String, val messageId: String) : PollCursor {
        override val since: String get() = messageId

        override fun toString(): String = "PollCursor.AfterMessage(topic=${topicForLog(topic)}, messageId=$messageId)"
    }

    /**
     * [epochSeconds]（UNIX 秒）以降を取りに行く位置。ntfy はサーバの時計で受け付けた時刻と比べる。
     * 端末の時計で置いた値は、端末とサーバの時計のずれの分だけ前後する。
     */
    data class FromTime(override val topic: String, val epochSeconds: Long) : PollCursor {
        override val since: String get() = epochSeconds.toString()

        override fun toString(): String = "PollCursor.FromTime(topic=${topicForLog(topic)}, epochSeconds=$epochSeconds)"
    }
}

/** [PollCursor] を覚えておく口（§3.2「FCM 経由」）。カーソルを 1 つだけ持つ。 */
interface PollCursorStore {

    /**
     * 保存したカーソルを返す。無いときは null を返す。保存値が壊れている、または形が合わない（id が ntfy の
     * メッセージ id の形でない、時刻が数でないなど）ときも null を返す。
     * 読み出し自体に失敗した（I/O の失敗）ときだけ例外を投げる。
     */
    suspend fun load(): PollCursor?

    /**
     * [cursor] を保存し、それまでのカーソルを置き換える。
     * 永続する実装は、戻った時点で書き終えている（このあとプロセスが止められても、次の [load] で読める）。
     */
    suspend fun save(cursor: PollCursor)

    /** 保存したカーソルを消す。無ければ何もしない。 */
    suspend fun clear()
}
