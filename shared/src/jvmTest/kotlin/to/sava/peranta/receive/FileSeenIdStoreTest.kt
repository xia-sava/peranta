package to.sava.peranta.receive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 重複排除キーのファイル（[FileSeenIdStore]、§3.4・§11）の追記・読み込み・書き直し・消去を検証する。 */
class FileSeenIdStoreTest {

    private val dir: File = Files.createTempDirectory("peranta-seen-ids").toFile()
    private val file: File = seenIdFileIn(dir)
    private val now = 1_000_000L
    private val later = now + 10_000L

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun line(id: String, expiresAt: Long): String =
        """{"id":"$id","expiresAtEpochMillis":$expiresAt}"""

    /** ファイルが無ければ空を返し、ファイルも作らない。 */
    @Test
    fun loadOnMissingFileIsEmpty() = runTest {
        assertEquals(emptyList(), FileSeenIdStore(file).loadUnexpired(now))
        assertFalse(file.exists())
    }

    /** 記録したキーは、別のインスタンス（再起動のあとに作るもの）からも記録した順に読める。 */
    @Test
    fun recordedIdsAreLoadedInOrderByAnotherInstance() = runTest {
        val store = FileSeenIdStore(file)
        store.record("a", later)
        store.record("b", later)
        store.record("c", later)

        assertEquals(listOf("a", "b", "c"), FileSeenIdStore(file).loadUnexpired(now))
    }

    /** 記録は 1 行 1 JSON で、id と失効時刻を持つ。 */
    @Test
    fun recordAppendsOneJsonLinePerId() = runTest {
        FileSeenIdStore(file).record("a", later)
        FileSeenIdStore(file).record("b", later + 1)

        assertEquals(listOf(line("a", later), line("b", later + 1)), file.readLines())
    }

    /** 読み込みは失効したキー（失効時刻が now より前）を落とし、ファイルからも取り除く。失効時刻ちょうどのキーは残る。 */
    @Test
    fun loadDropsExpiredIdsAndRewritesFile() = runTest {
        file.writeText(listOf(line("old", now - 1), line("edge", now), line("new", later)).joinToString("") { "$it\n" })

        val loaded = FileSeenIdStore(file).loadUnexpired(now)

        assertEquals(listOf("edge", "new"), loaded)
        assertEquals(listOf(line("edge", now), line("new", later)), file.readLines())
    }

    /** 壊れた行と空行は読み飛ばし、他の行を活かす。書き直しでファイルからも取り除く。 */
    @Test
    fun corruptLinesAreSkippedAndRemovedOnRewrite() = runTest {
        file.writeText(
            listOf(line("a", later), "not json", "", """{"id":"no-expiry"}""", """{"id":"b","expiresAt""", line("c", later))
                .joinToString("") { "$it\n" },
        )

        val loaded = FileSeenIdStore(file).loadUnexpired(now)

        assertEquals(listOf("a", "c"), loaded)
        assertEquals(listOf(line("a", later), line("c", later)), file.readLines())
    }

    /** 件数の上限を超えたときは新しいほうから上限まで残し、古いものを落とす。 */
    @Test
    fun loadKeepsNewestUpToCapacity() = runTest {
        val store = FileSeenIdStore(file, capacity = 3)
        (1..5).forEach { store.record("id$it", later) }

        assertEquals(listOf("id3", "id4", "id5"), store.loadUnexpired(now))
        assertEquals(3, file.readLines().size)
    }

    /** 落とすものが無ければ書き直さない（ファイルの中身はそのまま）。 */
    @Test
    fun loadLeavesFileAsIsWhenNothingIsDropped() = runTest {
        val content = listOf(line("a", later), line("b", later)).joinToString("") { "$it\n" }
        file.writeText(content)
        val leftover = File(dir, "seen-ids123.tmp").also { it.writeText("stale") }

        FileSeenIdStore(file).loadUnexpired(now)

        assertEquals(content, file.readText())
        assertTrue(leftover.exists(), "書き直しが走って一時ファイルが消えている")
    }

    /** 稼働中も、追記が一定件数に達すると件数の上限で書き直し、ファイルが上限を超えて伸び続けない。 */
    @Test
    fun recordCompactsToCapacityWhileRunning() = runTest {
        val store = FileSeenIdStore(file, capacity = 10)
        (1..COMPACTION_INTERVAL_APPENDS).forEach { store.record("id$it", later) }

        val lines = file.readLines()
        assertEquals(10, lines.size)
        assertEquals(line("id$COMPACTION_INTERVAL_APPENDS", later), lines.last())
    }

    /** 書き直す前に、書き直しの途中で止められて残った一時ファイルを消す。それ以外のファイルには触れない。 */
    @Test
    fun rewriteDeletesLeftoverTempFilesOnly() = runTest {
        file.writeText(line("old", now - 1) + "\n")
        val leftover = File(dir, "seen-ids123.tmp").also { it.writeText("stale") }
        val untouched = listOf(File(dir, "timeline456.tmp"), File(dir, "timeline.jsonl"), File(dir, "other.tmp"))
            .onEach { it.writeText("x") }

        FileSeenIdStore(file).loadUnexpired(now)

        assertFalse(leftover.exists())
        untouched.forEach { assertTrue(it.exists(), "消えている: ${it.name}") }
        assertEquals(emptyList(), file.readLines())
    }

    /**
     * 同じファイルを指す複数のインスタンスから並行に記録し、その途中で稼働中の書き直し（壊れた行を落とす）が
     * 挟まっても、記録は欠けず、行も混ざらず、一時ファイルも残らない。
     */
    @Test
    fun concurrentRecordsAcrossCompactionAreAllKept() {
        file.writeText("not json\n")
        val stores = List(CONCURRENT_INSTANCES) { FileSeenIdStore(file) }
        runBlocking(Dispatchers.IO) {
            stores.forEachIndexed { index, store ->
                repeat(RECORDS_PER_INSTANCE) { launch { store.record("s$index-$it", later) } }
            }
        }

        val lines = file.readLines()
        val loaded = runBlocking { FileSeenIdStore(file).loadUnexpired(now) }
        val expected = stores.indices.flatMap { index -> (0 until RECORDS_PER_INSTANCE).map { "s$index-$it" } }
        assertFalse("not json" in lines, "稼働中の書き直しが挟まっていない")
        assertEquals(expected.toSet(), loaded.toSet())
        assertEquals(expected.size, loaded.size)
        assertEquals(emptyList(), dir.listFiles().orEmpty().filter { isSeenIdTempFile(it.name) })
    }

    /** 最終行が途切れていても（追記の途中で止められた）、次の記録は別の行になり、途切れた行だけが壊れた行として落ちる。 */
    @Test
    fun recordAfterTruncatedLastLineStartsNewLine() = runTest {
        file.writeText(line("a", later) + "\n" + """{"id":"b","expiresAt""")
        val store = FileSeenIdStore(file)

        store.record("c", later)

        assertEquals(listOf("a", "c"), store.loadUnexpired(now))
        assertEquals(listOf(line("a", later), line("c", later)), file.readLines())
    }

    /** 書き直しに失敗しても、元のファイルのまま読み込みと記録が続く。 */
    @Test
    fun rewriteFailureKeepsOriginalFileAndContinues() = runTest {
        val original = listOf(line("old", now - 1), line("a", later)).joinToString("") { "$it\n" }
        file.writeText(original)
        val store = FileSeenIdStore(file, DEDUPE_CAPACITY, replaceLines = { _, _ -> throw IOException("disk full") })

        val loaded = store.loadUnexpired(now)
        store.record("b", later)

        assertEquals(listOf("a"), loaded)
        assertEquals(original + line("b", later) + "\n", file.readText())
        assertEquals(listOf("a", "b"), store.loadUnexpired(now))
    }

    /** 書き直しと消去が並行しても、消去のあとに書き直しの置き換えが古い内容を戻さない。 */
    @Test
    fun deleteDuringRewriteLeavesNothingBehind() {
        repeat(DELETE_RACE_ROUNDS) { round ->
            file.writeText(listOf(line("old", now - 1), line("a", later)).joinToString("") { "$it\n" })
            val store = FileSeenIdStore(file)
            val start = CountDownLatch(1)
            val loader = thread {
                start.await()
                runBlocking { store.loadUnexpired(now) }
            }
            val eraser = thread {
                start.await()
                deleteSeenIdFiles(dir)
            }

            start.countDown()
            loader.join()
            eraser.join()

            assertFalse(file.exists(), "消去のあとに残っている（${round + 1} 回目）")
            assertEquals(emptyList(), dir.listFiles().orEmpty().filter { isSeenIdTempFile(it.name) })
        }
    }

    /** 消去は記録の本体と書き直し中の一時ファイルを消し、同じディレクトリの他のファイルには触れない。 */
    @Test
    fun deleteSeenIdFilesRemovesStoreAndTempFilesOnly() {
        val erased = listOf(file, File(dir, "seen-ids789.tmp")).onEach { it.writeText("x") }
        val kept = listOf(File(dir, "timeline.jsonl"), File(dir, "timeline1.tmp"), File(dir, "other.tmp"))
            .onEach { it.writeText("x") }

        assertEquals(emptyList(), deleteSeenIdFiles(dir))

        erased.forEach { assertFalse(it.exists(), "残っている: ${it.name}") }
        kept.forEach { assertTrue(it.exists(), "消えている: ${it.name}") }
    }

    /** 書き直しの一時ファイルの名前の判定は、乱数名の一時ファイルに当たり、本体やタイムラインの一時ファイルには当たらない。 */
    @Test
    fun seenIdTempFileNamesAreRecognized() {
        assertTrue(isSeenIdTempFile("seen-ids8123.tmp"))
        assertFalse(isSeenIdTempFile("seen-ids.jsonl"))
        assertFalse(isSeenIdTempFile("timeline8123.tmp"))
        assertFalse(isSeenIdTempFile("other.tmp"))
    }

    private companion object {
        /** 並行記録のテストで同じファイルを指すインスタンスの数。 */
        const val CONCURRENT_INSTANCES = 3

        /** 並行記録のテストで各インスタンスが記録する件数。稼働中の書き直しが挟まるよう、その間隔を超える。 */
        const val RECORDS_PER_INSTANCE = 300

        /** 書き直しと消去を並行させる回数。 */
        const val DELETE_RACE_ROUNDS = 200
    }
}
