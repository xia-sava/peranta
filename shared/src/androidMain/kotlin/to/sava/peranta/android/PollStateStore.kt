package to.sava.peranta.android

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import to.sava.peranta.model.PerantaJson
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.receive.PollCursor
import to.sava.peranta.receive.PollCursorStore
import to.sava.peranta.receive.isNtfyMessageId
import java.io.IOException

/**
 * FCM で起こされたときのカーソルと、購読中の FCM topic を置く `SharedPreferences` の名前（§11）。
 * 設定（[androidSettings]）とは分ける。設定の保存は全項目を書き戻すため、同じ場所に置くと並行する設定の保存が
 * カーソルを古い値へ戻しうる。
 */
internal const val POLL_STATE_PREFS_NAME = "peranta-poll"

/** カーソル（[PollCursor]）を 1 つの JSON 文字列で置くキー。 */
private const val KEY_POLL_CURSOR = "pollCursor"

/** 購読中の FCM topic を置くキー。 */
private const val KEY_FCM_SUBSCRIBED_TOPIC = "fcmSubscribedTopic"

/**
 * カーソルの保存形式。位置がメッセージの id（[afterMessage]）か時刻（[fromTime]、UNIX 秒）かを項目の名前で持ち、
 * 値の形から推測しない。どちらか一方だけを持つ。
 */
@Serializable
private data class PollCursorRecord(
    val topic: String,
    val afterMessage: String? = null,
    val fromTime: Long? = null,
)

/** [cursor] を保存形式の文字列にする。 */
internal fun encodePollCursor(cursor: PollCursor): String = PerantaJson.encodeToString(
    when (cursor) {
        is PollCursor.AfterMessage -> PollCursorRecord(topic = cursor.topic, afterMessage = cursor.messageId)
        is PollCursor.FromTime -> PollCursorRecord(topic = cursor.topic, fromTime = cursor.epochSeconds)
    },
)

/**
 * 保存形式の文字列 [raw] をカーソルへ戻す。無いとき、壊れているとき、形が合わないとき（topic が空、id と時刻の
 * 両方がある・どちらも無い、id が ntfy のメッセージ id の形でない、時刻が正でない）は null を返す。
 */
internal fun decodePollCursor(raw: String?): PollCursor? {
    val record = raw?.let {
        try {
            PerantaJson.decodeFromString<PollCursorRecord>(it)
        } catch (_: IllegalArgumentException) {
            null
        }
    } ?: return null
    if (record.topic.isBlank()) return null
    return when {
        record.afterMessage != null && record.fromTime == null ->
            record.afterMessage.takeIf(::isNtfyMessageId)?.let { PollCursor.AfterMessage(record.topic, it) }

        record.fromTime != null && record.afterMessage == null ->
            record.fromTime.takeIf { it > 0 }?.let { PollCursor.FromTime(record.topic, it) }

        else -> null
    }
}

/** カーソルと購読状態を置く `SharedPreferences`。 */
private fun pollStatePreferences(context: Context): SharedPreferences =
    context.applicationContext.getSharedPreferences(POLL_STATE_PREFS_NAME, Context.MODE_PRIVATE)

/** [key] の文字列。無いとき・文字列でない値が入っているときは null。 */
private fun SharedPreferences.stringOrNull(key: String): String? =
    try {
        getString(key, null)
    } catch (_: ClassCastException) {
        null
    }

/**
 * [change] の変更を同期で書き込む（`commit`）。戻った時点で書き終えている。書き込めなかったときは [IOException] を投げる。
 * `apply` はディスクへの書き込みを後回しにして戻るため、書き終える前にプロセスが止められると変更が失われる。
 */
private fun SharedPreferences.commitOrThrow(change: SharedPreferences.Editor.() -> Unit) {
    if (!edit().apply(change).commit()) throw IOException("failed to write $POLL_STATE_PREFS_NAME")
}

/**
 * カーソルを `SharedPreferences`（[POLL_STATE_PREFS_NAME]）に置く [PollCursorStore]（§3.2「FCM 経由」・§11）。
 * 書き込みは同期で行い、戻った時点で書き終えている。読み書きは [ioDispatcher] で行う。
 */
internal class SharedPreferencesPollCursorStore(private val context: Context) : PollCursorStore {

    override suspend fun load(): PollCursor? = withContext(ioDispatcher) {
        decodePollCursor(pollStatePreferences(context).stringOrNull(KEY_POLL_CURSOR))
    }

    override suspend fun save(cursor: PollCursor) {
        val encoded = encodePollCursor(cursor)
        withContext(ioDispatcher) {
            pollStatePreferences(context).commitOrThrow { putString(KEY_POLL_CURSOR, encoded) }
        }
    }

    override suspend fun clear() {
        withContext(ioDispatcher) {
            pollStatePreferences(context).commitOrThrow { remove(KEY_POLL_CURSOR) }
        }
    }
}

/**
 * 購読中の FCM topic の記録を `SharedPreferences`（[POLL_STATE_PREFS_NAME]）に置く [FcmSubscriptionRecord]
 * （§3.2「FCM 経由」・§11）。書き込みは同期で行い、書き込めなかったときは [IOException] を投げる。読み書きは
 * [ioDispatcher] で行う。
 */
internal class SharedPreferencesFcmSubscriptionRecord(private val context: Context) : FcmSubscriptionRecord {

    override suspend fun load(): String? = withContext(ioDispatcher) {
        pollStatePreferences(context).stringOrNull(KEY_FCM_SUBSCRIBED_TOPIC)?.takeIf { it.isNotBlank() }
    }

    override suspend fun save(topic: String) {
        withContext(ioDispatcher) {
            pollStatePreferences(context).commitOrThrow { putString(KEY_FCM_SUBSCRIBED_TOPIC, topic) }
        }
    }

    override suspend fun clear() {
        withContext(ioDispatcher) {
            pollStatePreferences(context).commitOrThrow { remove(KEY_FCM_SUBSCRIBED_TOPIC) }
        }
    }
}
