package to.sava.peranta.android

import android.content.Context
import android.content.pm.ApplicationInfo
import co.touchlab.kermit.Logger
import com.russhwolf.settings.SharedPreferencesSettings
import com.russhwolf.settings.Settings
import to.sava.peranta.config.ConfigRepository
import to.sava.peranta.config.createSecretStore
import to.sava.peranta.platform.AndroidApp
import to.sava.peranta.platform.topicForLog

/** アプリ設定を保持する SharedPreferences 名。 */
private const val PREFS_NAME = "peranta-settings"

private val configLog = Logger.withTag("PerantaConfig")

private val receiveTopicLock = Any()

/** このプロセスで受信 topic を確定したか（[ensureReceiveTopicOnce]）。 */
@Volatile
private var receiveTopicEnsured = false

/**
 * Android の SharedPreferences を multiplatform-settings に橋渡しする。アプリ設定の本体（[PREFS_NAME]）は、受信 topic の
 * 確定を通すため [androidConfigRepository] の中でだけ開き、ここでは名前を必ず受け取る。
 */
fun androidSettings(context: Context, prefsName: String): Settings =
    SharedPreferencesSettings(context.getSharedPreferences(prefsName, Context.MODE_PRIVATE))

/** debug ビルド（debuggable）かどうか。TLS 強制の境界に使う（§16）。 */
private fun isDebuggableBuild(context: Context): Boolean =
    context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

/**
 * Android 用の [ConfigRepository] を生成する。秘密の保管も同じ settings を使う。
 * リリースビルドでは TLS を常に有効へ強制し、debug ビルドでは保存値（既定は有効）を尊重する（§16）。
 *
 * 返す前に、プロセスで 1 回だけ受信 topic を確定する（[ensureReceiveTopicOnce]）。Application・受け口・WorkManager の
 * 仕事・画面のどこから最初に読んでも、確定した受信 topic（旧版から引き継いだものを含む）が読める。
 */
fun androidConfigRepository(context: Context = AndroidApp.context): ConfigRepository =
    androidSettings(context, PREFS_NAME).let { settings ->
        ConfigRepository(settings, createSecretStore(settings), forceTls = !isDebuggableBuild(context))
    }.also(::ensureReceiveTopicOnce)

/**
 * 受信 topic を確定する（[ConfigRepository.ensureReceiveTopic]、§8）。プロセスで 1 回だけ行い、2 回目からは何もしない。
 * Android の受信 topic は名前部を持たないため、端末名は渡さない。
 *
 * 並行して呼ばれても、確定は 1 回だけ走り、ほかの呼び出しは確定を終えるまで待つ。確定が例外で終わったときは
 * 確定していないものとして例外をそのまま投げ、次の呼び出しでやり直す。
 * すべての情報の消去（§11）のあとは走り直さない。消去の前に必ず確定を済ませており、消去はアプリを終了するため、
 * 消した設定へ受信 topic を書き戻さない。
 */
private fun ensureReceiveTopicOnce(repository: ConfigRepository) {
    if (receiveTopicEnsured) return
    synchronized(receiveTopicLock) {
        if (receiveTopicEnsured) return
        val topic = repository.ensureReceiveTopic()
        receiveTopicEnsured = true
        configLog.i { "receive topic ensured: ${topicForLog(topic)}" }
    }
}
