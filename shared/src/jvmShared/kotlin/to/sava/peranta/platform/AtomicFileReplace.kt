package to.sava.peranta.platform

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * [target] の全内容を [lines]（UTF-8、各行を `\n` で終える）で置き換える。
 *
 * [target] と同じディレクトリに一時ファイル（[tempPrefix] と [tempSuffix] で名付ける）を作って全部書いてから、
 * 原子的に置き換える。途中で止められても [target] が半端な内容で置き換わることはない。
 * 原子的な置き換えができないときも、書き込みか置き換えに失敗したときも、一時ファイルを消してから例外を投げ、
 * [target] には触れない。ディレクトリは呼び出し側が用意しておく。
 */
internal fun replaceLinesAtomically(target: Path, lines: List<String>, tempPrefix: String, tempSuffix: String) {
    val content = lines.joinToString(separator = "") { "$it\n" }
    val tmp = Files.createTempFile(target.parent, tempPrefix, tempSuffix)
    try {
        Files.write(tmp, content.encodeToByteArray())
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (error: Throwable) {
        try {
            Files.deleteIfExists(tmp)
        } catch (cleanup: IOException) {
            error.addSuppressed(cleanup)
        }
        throw error
    }
}
