package to.sava.peranta.receive

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import to.sava.peranta.model.PerantaJson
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

/** 重複排除キーを記録するファイルの名前。 */
private const val SEEN_ID_FILE_NAME = "seen-ids.jsonl"

/** 書き直すときの一時ファイルの名前（[Files.createTempFile] へ渡す前置きと後置き）。 */
private const val SEEN_ID_TEMP_PREFIX = "seen-ids"
private const val SEEN_ID_TEMP_SUFFIX = ".tmp"

/** 行の区切り。 */
private const val LINE_SEPARATOR = '\n'

/**
 * 稼働中に件数の上限で書き直す追記件数の間隔。読み込みでも上限を超えた分を落とすため、
 * プロセスが長く生きて読み込みが挟まらないときに効く。
 */
internal const val COMPACTION_INTERVAL_APPENDS = 200

/**
 * 重複排除キーのファイルの読み書きと消去の排他。プロセス内の全インスタンスと [deleteSeenIdFiles] で共有する。
 * 同じファイルを指す別のインスタンス（受信パイプラインを組み直したときなど）が書き直している最中の一時ファイルを、
 * 止められて残ったものと取り違えて消さないようにし、書き直しと追記が入れ違って追記が失われないようにする。
 * 消去もこの中で行い、書き直しの置き換えが消去のあとに古い内容を戻さないようにする。
 */
private val seenIdFileLock = ReentrantLock()

/** [dir] に置く重複排除キーのファイル。 */
internal fun seenIdFileIn(dir: File): File = File(dir, SEEN_ID_FILE_NAME)

/** [name] が重複排除キーのファイルの書き直しに使う一時ファイルの名前か。 */
internal fun isSeenIdTempFile(name: String): Boolean =
    name.startsWith(SEEN_ID_TEMP_PREFIX) && name.endsWith(SEEN_ID_TEMP_SUFFIX)

/** [dir] 直下にある書き直し中の一時ファイル（[isSeenIdTempFile] に当たる通常のファイル）。 */
private fun seenIdTempFiles(dir: File): List<File> =
    dir.listFiles { file -> file.isFile && isSeenIdTempFile(file.name) }.orEmpty().toList()

/**
 * [dir] の重複排除キーのファイル（本体と書き直し中の一時ファイル）を消し、消せなかったものを返す。
 * [dir] 内のそれ以外のファイルには触れない。書き直しの最中なら、終わるのを待ってから消す。
 */
internal fun deleteSeenIdFiles(dir: File): List<File> = seenIdFileLock.withLock {
    (listOf(seenIdFileIn(dir)) + seenIdTempFiles(dir)).filterNot { it.delete() || !it.exists() }
}

/** [target] の全内容を [lines] で原子的に置き換える。一時ファイルは [isSeenIdTempFile] に当たる名前で作る。 */
private fun replaceSeenIdLines(target: Path, lines: List<String>) =
    replaceLinesAtomically(target, lines, SEEN_ID_TEMP_PREFIX, SEEN_ID_TEMP_SUFFIX)

/** ファイルの 1 行。重複排除キーと、それを覚えておく期限。 */
@Serializable
private data class SeenIdRecord(val id: String, val expiresAtEpochMillis: Long)

/**
 * 重複排除キーを 1 行 1 JSON（UTF-8、改行は `\n`）で [file] に記録する [SeenIdStore]（§3.4・§11）。
 *
 * 記録は 1 行の追記で行う。ファイルの末尾が改行で終わっていない（追記の途中で止められて最終行が
 * 途切れた）ときは、改行を前置してから追記し、途切れた行と新しい記録が 1 行に混ざらないようにする。
 * 読み込み（[loadUnexpired]）では失効した記録・壊れた行・件数の上限（[capacity]）を超えた古い記録を落とし、
 * 落としたものがあれば書き直す。稼働中も追記 [COMPACTION_INTERVAL_APPENDS] 件ごとに、壊れた行と
 * 件数の上限を超えた分を落として書き直す。書き直しは同じディレクトリの一時ファイルへ全部書いてから
 * 原子的に置き換える（[replaceLines]）ため、途中で止められても半端な内容で置き換わらない。
 * 書き直しに失敗したときはログに残して元のファイルを残し、読み込みと記録は続ける。
 *
 * ファイル I/O は [dispatcher] へ逃がす。読み書きはプロセス内の全インスタンスで共有する排他の中で行う。
 */
class FileSeenIdStore internal constructor(
    private val file: File,
    private val capacity: Int,
    private val replaceLines: (target: Path, lines: List<String>) -> Unit,
    private val json: Json = PerantaJson,
    private val dispatcher: CoroutineDispatcher = ioDispatcher,
    private val log: Logger = Logger.withTag("SeenIdStore"),
) : SeenIdStore {

    constructor(file: File, capacity: Int = DEDUPE_CAPACITY) : this(file, capacity, ::replaceSeenIdLines)

    /** 直近の書き直し（または書き直しの要否の確認）からの追記件数。[seenIdFileLock] の中で読み書きする。 */
    private var appendsSinceCompaction = 0

    override suspend fun loadUnexpired(now: Long): List<String> =
        withContext(dispatcher) {
            seenIdFileLock.withLock {
                val lines = readLinesLocked()
                val kept = decode(lines)
                    .filter { it.expiresAtEpochMillis >= now }
                    .takeLast(capacity)
                appendsSinceCompaction = 0
                if (kept.size < lines.size) rewriteLocked(kept)
                kept.map { it.id }
            }
        }

    override suspend fun record(id: String, expiresAtEpochMillis: Long) {
        val line = json.encodeToString(SeenIdRecord(id, expiresAtEpochMillis))
        withContext(dispatcher) {
            seenIdFileLock.withLock {
                file.parentFile?.mkdirs()
                val separator = if (endsWithoutLineSeparatorLocked()) LINE_SEPARATOR.toString() else ""
                file.appendText("$separator$line$LINE_SEPARATOR")
                if (++appendsSinceCompaction >= COMPACTION_INTERVAL_APPENDS) compactLocked()
            }
        }
    }

    /** ファイルが空でなく、末尾が改行で終わっていないか（最終行が途切れているか）。 */
    private fun endsWithoutLineSeparatorLocked(): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(raf.length() - 1)
            raf.read() != LINE_SEPARATOR.code
        }
    }

    /**
     * 件数の上限を超えた古い記録と壊れた行を落として書き直す。追記は済んでいるため、
     * 失敗してもログに残すだけにする。
     */
    private fun compactLocked() {
        appendsSinceCompaction = 0
        try {
            val lines = readLinesLocked()
            val kept = decode(lines).takeLast(capacity)
            if (kept.size < lines.size) rewriteLocked(kept)
        } catch (error: IOException) {
            log.w { "failed to compact seen ids (${failureForLog(error)})" }
        }
    }

    private fun readLinesLocked(): List<String> =
        if (file.exists()) file.readLines() else emptyList()

    /** [lines] を記録へ戻す。空行は飛ばし、壊れた行はログに残して読み飛ばす。 */
    private fun decode(lines: List<String>): List<SeenIdRecord> =
        lines.mapIndexedNotNull { index, line ->
            if (line.isBlank()) {
                null
            } else {
                try {
                    json.decodeFromString<SeenIdRecord>(line)
                } catch (e: SerializationException) {
                    log.w { "skipping corrupt seen id line ${index + 1} (${e::class.simpleName})" }
                    null
                }
            }
        }

    /**
     * 全内容を [records] で置き換える。先に、書き直しの途中で止められて残った一時ファイルを消す。
     * 失敗したときはログに残し、元のファイルを残して続ける。
     */
    private fun rewriteLocked(records: List<SeenIdRecord>) {
        try {
            val target = file.absoluteFile.toPath()
            val dir = target.parent
            Files.createDirectories(dir)
            seenIdTempFiles(dir.toFile())
                .filterNot { it.delete() || !it.exists() }
                .forEach { log.w { "failed to delete a leftover temp file ${it.name}" } }
            replaceLines(target, records.map { json.encodeToString(it) })
        } catch (error: IOException) {
            log.w { "failed to rewrite seen ids (${failureForLog(error)})" }
        }
    }
}
