package to.sava.peranta.android

import android.content.Context
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import to.sava.peranta.platform.failureForLog
import to.sava.peranta.platform.ioDispatcher

/**
 * 旧版が UnifiedPush の登録に使っていたライブラリ（unifiedpush connector 3.3.6）が、アプリの領域に残すデータベースの
 * 名前。ntfy アプリとの接続に使ったトークンと鍵が入っている。
 */
private const val UNIFIED_PUSH_CONNECTOR_DATABASE = "unifiedpush-connector"

/** 同じライブラリがアプリの領域に残す SharedPreferences の名前。データベースと同じく、接続用のトークンと鍵が入っている。 */
private const val UNIFIED_PUSH_CONNECTOR_PREFS = "unifiedpush.connector"

private val leftoverLog = Logger.withTag("UnifiedPushLeftovers")

private val leftoverScope = CoroutineScope(SupervisorJob() + ioDispatcher)

/**
 * 旧版の UnifiedPush のライブラリが残したデータベースと SharedPreferences を、あれば裏で消す（§11）。起動のたびに呼ぶ。
 * 消せなかったときはログに残して続け、次の起動でやり直す。
 */
fun eraseUnifiedPushLeftoversInBackground(context: Context) {
    val appContext = context.applicationContext
    leftoverScope.launch {
        eraseLeftover("database") {
            UNIFIED_PUSH_CONNECTOR_DATABASE !in appContext.databaseList() ||
                appContext.deleteDatabase(UNIFIED_PUSH_CONNECTOR_DATABASE)
        }
        eraseLeftover("preferences") { appContext.deleteSharedPreferences(UNIFIED_PUSH_CONNECTOR_PREFS) }
    }
}

/**
 * [erase] で旧版の [what]（ログに出す名前）を消す。[erase] は、消し終えたか元から無ければ真を返す。消せなかった
 * （偽を返した・例外で終わった）ときはログに残す。
 */
private fun eraseLeftover(what: String, erase: () -> Boolean) {
    val erased = try {
        erase()
    } catch (error: Exception) {
        leftoverLog.w { "failed to erase leftover unifiedpush $what (${failureForLog(error)})" }
        return
    }
    if (!erased) leftoverLog.w { "failed to erase leftover unifiedpush $what" }
}
