package to.sava.peranta.receive

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import to.sava.peranta.model.PerantaJson
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.platform.failureForLog
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.platform.replaceLinesAtomically
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 受信経路の計測を記録するファイルの名前。 */
private const val DELIVERY_RECORD_FILE_NAME = "delivery-records.jsonl"

/** 書き直すときの一時ファイルの名前（[Files.createTempFile] へ渡す前置きと後置き）。 */
private const val DELIVERY_RECORD_TEMP_PREFIX = "delivery-records"
private const val DELIVERY_RECORD_TEMP_SUFFIX = ".tmp"

/** 行の区切り。 */
private const val LINE_SEPARATOR = '\n'

/**
 * 受信経路の計測のファイルの読み書きと消去の排他。プロセス内の全インスタンスと [deleteDeliveryRecordFiles] で共有する。
 * 書き直しの最中の一時ファイルを止められて残ったものと取り違えて消さないようにし、書き直しと追記が入れ違って追記が
 * 失われないようにする。消去もこの中で行い、書き直しの置き換えが消去のあとに古い内容を戻さないようにする。
 */
private val deliveryRecordFileLock = ReentrantLock()

/** [dir] に置く受信経路の計測のファイル。 */
internal fun deliveryRecordFileIn(dir: File): File = File(dir, DELIVERY_RECORD_FILE_NAME)

/** [name] が受信経路の計測のファイルの書き直しに使う一時ファイルの名前か。 */
internal fun isDeliveryRecordTempFile(name: String): Boolean =
    name.startsWith(DELIVERY_RECORD_TEMP_PREFIX) && name.endsWith(DELIVERY_RECORD_TEMP_SUFFIX)

/** [dir] 直下にある書き直し中の一時ファイル（[isDeliveryRecordTempFile] に当たる通常のファイル）。 */
private fun deliveryRecordTempFiles(dir: File): List<File> =
    dir.listFiles { file -> file.isFile && isDeliveryRecordTempFile(file.name) }.orEmpty().toList()

/**
 * [dir] の受信経路の計測のファイル（本体と書き直し中の一時ファイル）を消し、消せなかったものを返す。
 * [dir] 内のそれ以外のファイルには触れない。書き直しの最中なら、終わるのを待ってから消す。
 */
internal fun deleteDeliveryRecordFiles(dir: File): List<File> = deliveryRecordFileLock.withLock {
    (listOf(deliveryRecordFileIn(dir)) + deliveryRecordTempFiles(dir)).filterNot { it.delete() || !it.exists() }
}

/** [target] の全内容を [lines] で原子的に置き換える。一時ファイルは [isDeliveryRecordTempFile] に当たる名前で作る。 */
private fun replaceDeliveryRecordLines(target: Path, lines: List<String>) =
    replaceLinesAtomically(target, lines, DELIVERY_RECORD_TEMP_PREFIX, DELIVERY_RECORD_TEMP_SUFFIX)

/**
 * 受信経路の計測を 1 行 1 JSON（UTF-8、改行は `\n`）で [file] に記録する [DeliveryRecordStore]（§3.2・§11）。
 *
 * 記録は 1 行の追記で行う。ファイルの末尾が改行で終わっていない（追記の途中で止められて最終行が途切れた）ときは、
 * 改行を前置してから追記し、途切れた行と新しい記録が 1 行に混ざらないようにする。
 * 読み込み（[loadRecent]）では保持期間（[retentionMillis]）を過ぎた記録・壊れた行・件数の上限（[capacity]）を
 * 超えた古い記録を落とし、落としたものがあれば書き直す。置き場を用意したとき（[startCompaction]）と、稼働中の
 * 追記 [COMPACTION_INTERVAL_APPENDS] 件ごとにも、同じ条件で書き直す。書き直しは同じディレクトリの一時ファイルへ全部書いてから原子的に置き換える（[replaceLines]）
 * ため、途中で止められても半端な内容で置き換わらない。書き直しに失敗したときはログに残して元のファイルを残し、
 * 読み込みと記録は続ける。
 *
 * ファイル I/O は [dispatcher] へ逃がす。読み書きはプロセス内の全インスタンスで共有する排他の中で行う。
 */
class FileDeliveryRecordStore internal constructor(
    private val file: File,
    private val retentionMillis: Long,
    private val capacity: Int,
    private val replaceLines: (target: Path, lines: List<String>) -> Unit = ::replaceDeliveryRecordLines,
    private val now: () -> Long = ::nowEpochMillis,
    private val json: Json = PerantaJson,
    private val dispatcher: CoroutineDispatcher = ioDispatcher,
    private val log: Logger = Logger.withTag("DeliveryRecords"),
) : DeliveryRecordStore {

    constructor(file: File) : this(file, DELIVERY_RECORD_RETENTION_MILLIS, DELIVERY_RECORD_CAPACITY)

    /** 直近の書き直し（または書き直しの要否の確認）からの追記件数。[deliveryRecordFileLock] の中で読み書きする。 */
    private var appendsSinceCompaction = 0

    override suspend fun append(record: DeliveryRecord) {
        val line = json.encodeToString(DeliveryRecord.serializer(), record)
        withContext(dispatcher) {
            deliveryRecordFileLock.withLock {
                file.parentFile?.mkdirs()
                val separator = if (endsWithoutLineSeparatorLocked()) LINE_SEPARATOR.toString() else ""
                file.appendText("$separator$line$LINE_SEPARATOR")
                if (++appendsSinceCompaction >= COMPACTION_INTERVAL_APPENDS) compactLocked()
            }
        }
    }

    /**
     * 書き直しの要否の確認（保持期間を過ぎた記録・壊れた行・件数の上限を超えた古い記録があれば書き直す）を [scope] で
     * 1 回始める。プロセスごとに置き場を用意したときに呼ぶ。稼働中の書き直しは追記の件数で数えるため、1 回のプロセスの
     * 追記がその間隔に届かないことが続いても、ファイルが保持期間と上限を超えて伸び続けないようにする。
     * ファイルが無ければ何も書かない（消去のあとに書き戻さない）。失敗はログに残す。
     */
    fun startCompaction(scope: CoroutineScope): Job = scope.launch {
        try {
            withContext(dispatcher) { deliveryRecordFileLock.withLock { compactLocked() } }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to compact delivery records (${failureForLog(error)})" }
        }
    }

    override suspend fun loadRecent(now: Long): List<DeliveryRecord> =
        withContext(dispatcher) {
            deliveryRecordFileLock.withLock {
                appendsSinceCompaction = 0
                val lines = readLinesLocked()
                keptOf(lines, now).also { kept -> if (kept.size < lines.size) rewriteLocked(kept) }
            }
        }

    /** [lines] のうち残す記録。壊れた行・保持期間を過ぎた記録・件数の上限を超えた古い記録を落とす。 */
    private fun keptOf(lines: List<String>, now: Long): List<DeliveryRecord> =
        decode(lines)
            .filter { it.receivedAtEpochMillis >= now - retentionMillis }
            .takeLast(capacity)

    /** ファイルが空でなく、末尾が改行で終わっていないか（最終行が途切れているか）。 */
    private fun endsWithoutLineSeparatorLocked(): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(raf.length() - 1)
            raf.read() != LINE_SEPARATOR.code
        }
    }

    /**
     * 保持期間を過ぎた記録・件数の上限を超えた古い記録・壊れた行を落として書き直す。追記は済んでいるため、
     * 失敗してもログに残すだけにする。
     */
    private fun compactLocked() {
        appendsSinceCompaction = 0
        try {
            val lines = readLinesLocked()
            val kept = keptOf(lines, now())
            if (kept.size < lines.size) rewriteLocked(kept)
        } catch (error: IOException) {
            log.w { "failed to compact delivery records (${failureForLog(error)})" }
        }
    }

    private fun readLinesLocked(): List<String> =
        if (file.exists()) file.readLines() else emptyList()

    /**
     * [lines] を記録へ戻す。空行は飛ばし、壊れた行（今の版が読めない種別・経路の行を含む）は読み飛ばす。
     * 読み飛ばした行は、件数と最初の行の番号をまとめて 1 行のログに残す。読めない行が多数あってもログを埋めないため。
     */
    private fun decode(lines: List<String>): List<DeliveryRecord> {
        val skipped = mutableListOf<Int>()
        val records = lines.mapIndexedNotNull { index, line ->
            if (line.isBlank()) {
                null
            } else {
                try {
                    json.decodeFromString(DeliveryRecord.serializer(), line)
                } catch (e: SerializationException) {
                    skipped += index + 1
                    null
                }
            }
        }
        skipped.firstOrNull()?.let { first ->
            log.w { "skipping ${skipped.size} corrupt delivery record line(s), first at line $first" }
        }
        return records
    }

    /**
     * 全内容を [records] で置き換える。先に、書き直しの途中で止められて残った一時ファイルを消す。
     * 失敗したときはログに残し、元のファイルを残して続ける。
     */
    private fun rewriteLocked(records: List<DeliveryRecord>) {
        try {
            val target = file.absoluteFile.toPath()
            val dir = target.parent
            Files.createDirectories(dir)
            deliveryRecordTempFiles(dir.toFile())
                .filterNot { it.delete() || !it.exists() }
                .forEach { log.w { "failed to delete a leftover temp file ${it.name}" } }
            replaceLines(target, records.map { json.encodeToString(DeliveryRecord.serializer(), it) })
        } catch (error: IOException) {
            log.w { "failed to rewrite delivery records (${failureForLog(error)})" }
        }
    }
}
