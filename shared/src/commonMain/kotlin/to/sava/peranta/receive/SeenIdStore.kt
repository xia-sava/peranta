package to.sava.peranta.receive

/**
 * 受信の重複排除キーを、記録した時刻から覚えておく時間（§3.4）。
 * サーバはメッセージを `cache-duration`（24 時間、§9）のあいだだけ保持し、それより古いメッセージは
 * 二度と届かないため、これより長く覚えておく必要はない。
 */
const val SEEN_ID_RETENTION_MILLIS: Long = 24 * 60 * 60 * 1000L

/**
 * 受信の重複排除キー（[ReceivePipeline] が重複を捨てるために覚える payload.id など）を、
 * プロセスの再起動をまたいで覚えておく口（§3.4）。
 * [ReceivePipeline] は起動時（[ReceivePipeline.loadHistory]）に失効していない重複排除キーを読み込み、
 * 初めて受け取った重複排除キーを失効時刻とともに記録する。
 */
interface SeenIdStore {

    /**
     * 失効していない（失効時刻が [now] 以降の）重複排除キーを、記録した順に返す。
     * 永続する実装は、失効した重複排除キーを落として書き直す。
     */
    suspend fun loadUnexpired(now: Long): List<String>

    /**
     * [id] を [expiresAtEpochMillis] まで覚える。
     * 永続する実装は、戻った時点で書き終えている（このあとプロセスが止められても、次の [loadUnexpired] で読める）。
     * 書き込みを OS へ渡すまでで、ディスクへの同期（fsync）はしない。
     */
    suspend fun record(id: String, expiresAtEpochMillis: Long)
}

/**
 * 何も永続しない [SeenIdStore]。重複排除は [ReceivePipeline] のプロセス内のメモリだけで効き、
 * プロセスが終われば忘れる。
 */
object NonPersistentSeenIdStore : SeenIdStore {

    override suspend fun loadUnexpired(now: Long): List<String> = emptyList()

    override suspend fun record(id: String, expiresAtEpochMillis: Long) {}
}
