package to.sava.peranta.net

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** WebSocket 購読の接続状態。将来のトレイ接続状態表示にも用いる。 */
enum class NtfyConnectionState {
    /** 未接続・切断中。 */
    DISCONNECTED,

    /** 接続試行中（open 未受領）。 */
    CONNECTING,

    /** open イベントを受領し購読が確立した状態。 */
    SUBSCRIBED,
}

/**
 * ntfy への publish（HTTP POST）と subscribe（WebSocket 購読）を提供する。
 * テストではフェイク実装に差し替えられるよう interface とする。
 */
interface NtfyClient {

    /** 直近の購読接続状態。複数 topic を同時購読しない前提で単一状態を公開する。 */
    val connectionState: StateFlow<NtfyConnectionState>

    /**
     * [topic] へ [body] を POST する。
     * [cache] が true のときは `Cache` ヘッダを付けず、サーバの `cache-duration`（§9）に従って保持させる。
     * false のときは `Cache: no` を付け、サーバに残さない。
     * 優先度は宛先に依らず [NTFY_PUBLISH_PRIORITY] とし、ntfy に FCM へ high で知らせさせる（§9）。
     */
    suspend fun publish(topic: String, body: String, cache: Boolean = true)

    /**
     * [topic] を WebSocket 購読し、本文イベントのみを流す。
     * 切断時は指数バックオフで自動再接続し、Flow は明示キャンセルまで完了しない。
     */
    fun subscribe(topic: String): Flow<NtfyEvent>

    /**
     * [topic] のキャッシュ済みメッセージ履歴を HTTP ポーリングで取得する（ロスター構築用、§3.5）。
     * [since] は ntfy の since クエリ値（既定 "all" で全キャッシュ）。本文イベントのみを返す。
     * 永続接続を持たない送信端末でも control topic からロスターを組めるようにする。
     * 既定では空を返し、履歴取得を要する実装（[KtorNtfyClient]）が上書きする。
     */
    suspend fun fetchHistory(topic: String, since: String = "all"): List<NtfyEvent> = emptyList()
}
