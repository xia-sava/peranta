package to.sava.peranta

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import to.sava.peranta.android.PerantaFcm
import to.sava.peranta.receive.PollTrigger

/**
 * debug ビルド限定の、FCM で起こされたときの経路の入口（§16）。FCM の受け口と同じ経路（取りに行く処理と、
 * 待ちきれない・失敗したときのやり直しの仕事の予約）を走らせる。FCM を通さずに、ローカルの ntfy からの取得から
 * 受信処理までを確かめるのに使う。
 *
 * `am broadcast -a to.sava.peranta.DEBUG_POLL -p to.sava.peranta --es topic <topic> --el time <UNIX 秒> --es pollId <id>`
 * で起こす。extra はどれも省ける（省いた値はきっかけに無いものとして扱う）。
 */
class DebugPollReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val trigger = PollTrigger(
            topic = intent.getStringExtra(EXTRA_TOPIC),
            messageEpochSeconds = if (intent.hasExtra(EXTRA_TIME)) intent.getLongExtra(EXTRA_TIME, 0) else null,
            messageId = intent.getStringExtra(EXTRA_POLL_ID),
        )
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        scope.launch {
            try {
                PerantaFcm.handleWake(appContext, trigger, delivery = null)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION = "to.sava.peranta.DEBUG_POLL"
        const val EXTRA_TOPIC = "topic"
        const val EXTRA_TIME = "time"
        const val EXTRA_POLL_ID = "pollId"
    }
}
