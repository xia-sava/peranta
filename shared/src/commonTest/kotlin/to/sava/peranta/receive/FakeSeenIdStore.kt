package to.sava.peranta.receive

/**
 * メモリ上に記録を保持するテスト用 [SeenIdStore]。同じインスタンスを別のパイプラインへ渡すと、
 * プロセスの再起動をまたいで残る記録として振る舞う。
 * [failRecord] / [failLoad] を true にすると、記録・読み込みが例外を投げる（永続の失敗の再現）。
 */
class FakeSeenIdStore : SeenIdStore {

    /** 記録した id と失効時刻の組を、記録した順に持つ。 */
    val records = mutableListOf<Pair<String, Long>>()

    var failRecord = false
    var failLoad = false

    /** 記録済みの id。 */
    val recordedIds: List<String> get() = records.map { it.first }

    override suspend fun loadUnexpired(now: Long): List<String> {
        if (failLoad) error("seen id store unavailable")
        records.removeAll { (_, expiresAt) -> expiresAt < now }
        return recordedIds
    }

    override suspend fun record(id: String, expiresAtEpochMillis: Long) {
        if (failRecord) error("seen id store unavailable")
        records.add(id to expiresAtEpochMillis)
    }
}
