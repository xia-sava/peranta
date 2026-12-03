package to.sava.peranta.receive

/**
 * メモリ上にカーソルを保持するテスト用 [PollCursorStore]。
 * [failLoad] / [failSave] / [failClear] を true にすると、読み込み・保存・消去が例外を投げる（I/O の失敗の再現）。
 */
class FakePollCursorStore(
    /** 今のカーソル。 */
    var cursor: PollCursor? = null,
) : PollCursorStore {

    /** 保存したカーソル。保存した順に持つ。 */
    val saved = mutableListOf<PollCursor>()

    /** 消去した回数。 */
    var clearCount = 0

    var failLoad = false
    var failSave = false
    var failClear = false

    override suspend fun load(): PollCursor? {
        if (failLoad) error("poll cursor store unavailable")
        return cursor
    }

    override suspend fun save(cursor: PollCursor) {
        if (failSave) error("poll cursor store unavailable")
        saved.add(cursor)
        this.cursor = cursor
    }

    override suspend fun clear() {
        if (failClear) error("poll cursor store unavailable")
        clearCount++
        cursor = null
    }
}
