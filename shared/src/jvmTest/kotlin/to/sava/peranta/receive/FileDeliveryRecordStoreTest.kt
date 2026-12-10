package to.sava.peranta.receive

import co.touchlab.kermit.Severity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import to.sava.peranta.model.PerantaJson
import to.sava.peranta.platform.RecordingLogWriter
import to.sava.peranta.platform.recordingLogger
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 受信経路の計測のファイル（[FileDeliveryRecordStore]、§3.2・§11）の追記・読み込み・書き直し・消去を検証する。 */
class FileDeliveryRecordStoreTest {

    private val dir: File = Files.createTempDirectory("peranta-delivery-records").toFile()
    private val file: File = deliveryRecordFileIn(dir)
    private val now = 100 * RETENTION
    private val recent = now - 1_000L

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    /** 保持期間・件数の上限・時計を差し替えた置き場。[replaceLines] を渡すと書き直しも差し替える。 */
    private fun store(
        capacity: Int = DELIVERY_RECORD_CAPACITY,
        replaceLines: ((Path, List<String>) -> Unit)? = null,
    ): FileDeliveryRecordStore =
        replaceLines?.let { FileDeliveryRecordStore(file, RETENTION, capacity, replaceLines = it, now = { now }) }
            ?: FileDeliveryRecordStore(file, RETENTION, capacity, now = { now })

    private fun message(at: Long, id: String) = ReceivedMessageRecord(
        receivedAtEpochMillis = at,
        route = DeliveryRoute.FCM,
        outcome = DeliveryOutcome.PROCESSED,
        payloadId = id,
    )

    /** [records] を 1 行 1 JSON で並べたファイルの中身。 */
    private fun content(vararg records: DeliveryRecord): String = records.joinToString("") { line(it) + "\n" }

    private fun wake(at: Long) =
        FcmWakeRecord(receivedAtEpochMillis = at, source = WakeSource.FCM, result = WakeResult.FETCHED)

    private fun line(record: DeliveryRecord): String = PerantaJson.encodeToString(DeliveryRecord.serializer(), record)

    private fun ids(records: List<DeliveryRecord>): List<String?> =
        records.map { (it as? ReceivedMessageRecord)?.payloadId }

    /** ファイルが無ければ空を返し、ファイルも作らない。 */
    @Test
    fun loadOnMissingFileIsEmpty() = runTest {
        assertEquals(emptyList(), store().loadRecent(now))
        assertFalse(file.exists())
    }

    /** 記録したものは、別のインスタンス（再起動のあとに作るもの）からも記録した順に、種別を保って読める。 */
    @Test
    fun appendedRecordsAreLoadedInOrderByAnotherInstance() = runTest {
        val records = listOf(message(recent, "a"), wake(recent), message(recent, "b"))
        val writer = store()
        records.forEach { writer.append(it) }

        assertEquals(records, store().loadRecent(now))
    }

    /** 記録は種別の名前を持つ 1 行 1 JSON で追記する。 */
    @Test
    fun appendWritesOneJsonLinePerRecord() = runTest {
        store().append(message(recent, "a"))
        store().append(wake(recent))

        val lines = file.readLines()
        assertEquals(listOf(line(message(recent, "a")), line(wake(recent))), lines)
        assertTrue(lines[0].contains("\"type\":\"message\""), lines[0])
        assertTrue(lines[1].contains("\"type\":\"fcmWake\""), lines[1])
    }

    /** 読み込みは保持期間を過ぎた記録を落とし、ファイルからも取り除く。保持期間の始まりちょうどの記録は残る。 */
    @Test
    fun loadDropsRecordsOlderThanRetentionAndRewrites() = runTest {
        val old = message(now - RETENTION - 1, "old")
        val edge = message(now - RETENTION, "edge")
        val fresh = message(recent, "fresh")
        file.writeText(content(old, edge, fresh))

        val loaded = store().loadRecent(now)

        assertEquals(listOf("edge", "fresh"), ids(loaded))
        assertEquals(listOf(line(edge), line(fresh)), file.readLines())
    }

    /** 壊れた行・空行・知らない種別の行は読み飛ばし、他の行を活かす。書き直しでファイルからも取り除く。 */
    @Test
    fun corruptLinesAreSkippedAndRemovedOnRewrite() = runTest {
        val a = message(recent, "a")
        val c = message(recent, "c")
        val unknownType = """{"type":"bogus","receivedAtEpochMillis":1}"""
        val truncated = """{"type":"message","rec"""
        file.writeText(listOf(line(a), "not json", "", unknownType, truncated, line(c)).joinToString("") { "$it\n" })

        val loaded = store().loadRecent(now)

        assertEquals(listOf("a", "c"), ids(loaded))
        assertEquals(listOf(line(a), line(c)), file.readLines())
    }

    /**
     * 旧版が残した経路 `unifiedPush` の記録は読めない行として読み飛ばし、他の記録を活かす。書き直しでファイルからも
     * 取り除く。読み飛ばした行が多くても、警告は件数をまとめた 1 行だけにする。
     */
    @Test
    fun legacyUnifiedPushRecordsAreSkippedWithSingleWarning() = runTest {
        val kept = message(recent, "kept")
        val legacy = line(message(recent, "legacy")).replace("\"route\":\"fcm\"", "\"route\":\"unifiedPush\"")
        assertTrue(legacy.contains("\"route\":\"unifiedPush\""), legacy)
        file.writeText((List(LEGACY_LINES) { legacy } + line(kept)).joinToString("") { "$it\n" })
        val writer = RecordingLogWriter()
        val store = FileDeliveryRecordStore(
            file,
            RETENTION,
            DELIVERY_RECORD_CAPACITY,
            now = { now },
            log = recordingLogger(writer, "DeliveryRecords"),
        )

        val loaded = store.loadRecent(now)

        assertEquals(listOf("kept"), ids(loaded))
        assertEquals(listOf(line(kept)), file.readLines())
        val warnings = writer.recorded.filter { it.startsWith(Severity.Warn.name) }
        assertEquals(1, warnings.size, "$warnings")
        assertTrue(warnings.single().contains("$LEGACY_LINES"), warnings.single())
    }

    /** 件数の上限を超えたときは新しいほうから上限まで残し、古いものを落とす。 */
    @Test
    fun loadKeepsNewestUpToCapacity() = runTest {
        val writer = store(capacity = 3)
        (1..5).forEach { writer.append(message(recent, "id$it")) }

        assertEquals(listOf("id3", "id4", "id5"), ids(writer.loadRecent(now)))
        assertEquals(3, file.readLines().size)
    }

    /** 落とすものが無ければ書き直さない（ファイルの中身も、残っていた一時ファイルもそのまま）。 */
    @Test
    fun loadLeavesFileAsIsWhenNothingIsDropped() = runTest {
        val original = content(message(recent, "a"), wake(recent))
        file.writeText(original)
        val leftover = File(dir, "delivery-records123.tmp").also { it.writeText("stale") }

        store().loadRecent(now)

        assertEquals(original, file.readText())
        assertTrue(leftover.exists(), "書き直しが走って一時ファイルが消えている")
    }

    /** 稼働中も、追記が一定件数に達すると保持期間と件数の上限で書き直し、ファイルが伸び続けない。 */
    @Test
    fun appendCompactsWhileRunning() = runTest {
        file.writeText(line(message(now - RETENTION - 1, "old")) + "\n")
        val writer = store(capacity = 10)
        (1..COMPACTION_INTERVAL_APPENDS).forEach { writer.append(message(recent, "id$it")) }

        val lines = file.readLines()
        assertEquals(10, lines.size)
        assertFalse(lines.any { it.contains("\"old\"") }, "保持期間を過ぎた記録が残っている")
        assertEquals(line(message(recent, "id$COMPACTION_INTERVAL_APPENDS")), lines.last())
    }

    /**
     * プロセスごとに置き場を用意し直し（別のインスタンス）、それぞれの追記が稼働中の書き直しの間隔に届かなくても、
     * 用意したときの書き直しの要否の確認（[FileDeliveryRecordStore.startCompaction]）で、ファイルは件数の上限と
     * 保持期間を超えて伸び続けない。
     */
    @Test
    fun compactionOnStartKeepsFileBoundedAcrossShortLivedInstances() = runTest {
        file.writeText(content(message(now - RETENTION - 1, "old")))

        repeat(SHORT_LIVED_ROUNDS) { round ->
            val writer = store(capacity = 10)
            writer.startCompaction(this).join()
            assertTrue(file.readLines().size <= 10, "上限を超えている（${round + 1} 回目）")
            repeat(APPENDS_PER_SHORT_LIVED_ROUND) { writer.append(message(recent, "r$round-$it")) }
        }
        store(capacity = 10).startCompaction(this).join()

        val lines = file.readLines()
        assertEquals(10, lines.size)
        assertFalse(lines.any { it.contains("\"old\"") }, "保持期間を過ぎた記録が残っている")
    }

    /** ファイルが無ければ、用意したときの書き直しの要否の確認は何も書かない（消去のあとに書き戻さない）。 */
    @Test
    fun compactionOnStartDoesNotCreateMissingFile() = runTest {
        store().startCompaction(this).join()

        assertFalse(file.exists())
        assertEquals(emptyList(), dir.listFiles().orEmpty().toList())
    }

    /** 書き直す前に、書き直しの途中で止められて残った一時ファイルを消す。それ以外のファイルには触れない。 */
    @Test
    fun rewriteDeletesLeftoverTempFilesOnly() = runTest {
        file.writeText(line(message(now - RETENTION - 1, "old")) + "\n")
        val leftover = File(dir, "delivery-records123.tmp").also { it.writeText("stale") }
        val untouched = listOf(File(dir, "seen-ids456.tmp"), File(dir, "timeline.jsonl"), File(dir, "other.tmp"))
            .onEach { it.writeText("x") }

        store().loadRecent(now)

        assertFalse(leftover.exists())
        untouched.forEach { assertTrue(it.exists(), "消えている: ${it.name}") }
        assertEquals(emptyList(), file.readLines())
    }

    /** 最終行が途切れていても（追記の途中で止められた）、次の記録は別の行になり、途切れた行だけが壊れた行として落ちる。 */
    @Test
    fun appendAfterTruncatedLastLineStartsNewLine() = runTest {
        file.writeText(line(message(recent, "a")) + "\n" + """{"type":"message","rec""")
        val writer = store()

        writer.append(message(recent, "c"))

        assertEquals(listOf("a", "c"), ids(writer.loadRecent(now)))
        assertEquals(listOf(line(message(recent, "a")), line(message(recent, "c"))), file.readLines())
    }

    /** 書き直しに失敗しても、元のファイルのまま読み込みと記録が続く。 */
    @Test
    fun rewriteFailureKeepsOriginalFileAndContinues() = runTest {
        val original = content(message(now - RETENTION - 1, "old"), message(recent, "a"))
        file.writeText(original)
        val writer = store(replaceLines = { _, _ -> throw IOException("disk full") })

        val loaded = writer.loadRecent(now)
        writer.append(message(recent, "b"))

        assertEquals(listOf("a"), ids(loaded))
        assertEquals(original + line(message(recent, "b")) + "\n", file.readText())
        assertEquals(listOf("a", "b"), ids(writer.loadRecent(now)))
    }

    /**
     * 同じファイルを指す複数のインスタンスから並行に記録し、その途中で稼働中の書き直し（壊れた行を落とす）が
     * 挟まっても、記録は欠けず、行も混ざらず、一時ファイルも残らない。
     */
    @Test
    fun concurrentAppendsAcrossCompactionAreAllKept() {
        file.writeText("not json\n")
        val stores = List(CONCURRENT_INSTANCES) { store() }
        runBlocking(Dispatchers.IO) {
            stores.forEachIndexed { index, store ->
                repeat(RECORDS_PER_INSTANCE) { launch { store.append(message(recent, "s$index-$it")) } }
            }
        }

        val lines = file.readLines()
        val loaded = runBlocking { store().loadRecent(now) }
        val expected = stores.indices.flatMap { index -> (0 until RECORDS_PER_INSTANCE).map { "s$index-$it" } }
        assertFalse("not json" in lines, "稼働中の書き直しが挟まっていない")
        assertEquals(expected.toSet(), ids(loaded).toSet())
        assertEquals(expected.size, loaded.size)
        assertEquals(emptyList(), dir.listFiles().orEmpty().filter { isDeliveryRecordTempFile(it.name) })
    }

    /** 書き直しと消去が並行しても、消去のあとに書き直しの置き換えが古い内容を戻さない。 */
    @Test
    fun deleteDuringRewriteLeavesNothingBehind() {
        repeat(DELETE_RACE_ROUNDS) { round ->
            file.writeText(content(message(now - RETENTION - 1, "old"), message(recent, "a")))
            val writer = store()
            val start = CountDownLatch(1)
            val loader = thread {
                start.await()
                runBlocking { writer.loadRecent(now) }
            }
            val eraser = thread {
                start.await()
                deleteDeliveryRecordFiles(dir)
            }

            start.countDown()
            loader.join()
            eraser.join()

            assertFalse(file.exists(), "消去のあとに残っている（${round + 1} 回目）")
            assertEquals(emptyList(), dir.listFiles().orEmpty().filter { isDeliveryRecordTempFile(it.name) })
        }
    }

    /** 消去は記録の本体と書き直し中の一時ファイルを消し、同じディレクトリの他のファイルには触れない。 */
    @Test
    fun deleteDeliveryRecordFilesRemovesStoreAndTempFilesOnly() {
        val erased = listOf(file, File(dir, "delivery-records789.tmp")).onEach { it.writeText("x") }
        val kept = listOf("seen-ids.jsonl", "seen-ids1.tmp", "timeline.jsonl", "other.tmp")
            .map { File(dir, it).also { file -> file.writeText("x") } }

        assertEquals(emptyList(), deleteDeliveryRecordFiles(dir))

        erased.forEach { assertFalse(it.exists(), "残っている: ${it.name}") }
        kept.forEach { assertTrue(it.exists(), "消えている: ${it.name}") }
    }

    /** 書き直しの一時ファイルの名前の判定は、乱数名の一時ファイルに当たり、本体や他の一時ファイルには当たらない。 */
    @Test
    fun deliveryRecordTempFileNamesAreRecognized() {
        assertTrue(isDeliveryRecordTempFile("delivery-records8123.tmp"))
        assertFalse(isDeliveryRecordTempFile("delivery-records.jsonl"))
        assertFalse(isDeliveryRecordTempFile("seen-ids8123.tmp"))
        assertFalse(isDeliveryRecordTempFile("timeline8123.tmp"))
        assertFalse(isDeliveryRecordTempFile("other.tmp"))
    }

    private companion object {
        /** テストで使う保持期間。 */
        const val RETENTION = 10_000L

        /** 並行記録のテストで同じファイルを指すインスタンスの数。 */
        const val CONCURRENT_INSTANCES = 3

        /** 並行記録のテストで各インスタンスが記録する件数。稼働中の書き直しが挟まるよう、その間隔を超える。 */
        const val RECORDS_PER_INSTANCE = 300

        /** 書き直しと消去を並行させる回数。 */
        const val DELETE_RACE_ROUNDS = 200

        /** 置き場を用意し直す回数（プロセスの起動を模す）。 */
        const val SHORT_LIVED_ROUNDS = 10

        /** 用意し直すたびの追記件数。稼働中の書き直しの間隔に届かない。 */
        const val APPENDS_PER_SHORT_LIVED_ROUND = 7

        /** 旧版が残した経路 `unifiedPush` の行の数。 */
        const val LEGACY_LINES = 50
    }
}
