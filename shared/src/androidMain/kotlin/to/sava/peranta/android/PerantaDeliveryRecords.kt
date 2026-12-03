package to.sava.peranta.android

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.receive.DeliveryRecord
import to.sava.peranta.receive.DeliveryRecorder
import to.sava.peranta.receive.FileDeliveryRecordStore
import to.sava.peranta.receive.deliveryRecordFileIn

/**
 * 受信経路の計測を記録するか（§3.2「受信経路の計測」・§11）。計測を表示する端末と揃え、取りに行ける設定
 * （[pollReceiveTopicOf]）がある端末でだけ記録する。受信を閉じたあと（[closed]）は、消した記録へ書き戻さないよう
 * 記録しない。FCM で起こされた 1 回・UnifiedPush と FCM の経路で受信処理へ渡したメッセージの、どれにも同じ判断を使う。
 */
internal fun deliveryRecordingEnabled(closed: Boolean, config: PerantaConfig): Boolean =
    !closed && pollReceiveTopicOf(config) != null

/**
 * Android の受信経路の計測の記録（§3.2「受信経路の計測」・§11）。`filesDir` の [FileDeliveryRecordStore] と記録係を
 * プロセス内で 1 つずつ共有する（稼働中の書き直しの間隔をインスタンスごとに数えるため）。
 * 置き場を用意したときに、書き直しの要否の確認をプロセスの寿命のスコープで 1 回始める（受信処理の排他の外で走る）。
 */
internal object PerantaDeliveryRecords {

    /** 書き直しの要否の確認を走らせるプロセスの寿命のスコープ。 */
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    private var sharedStore: FileDeliveryRecordStore? = null

    @Volatile
    private var sharedRecorder: DeliveryRecorder? = null

    private fun store(appContext: Context): FileDeliveryRecordStore =
        sharedStore ?: synchronized(this) {
            sharedStore ?: FileDeliveryRecordStore(deliveryRecordFileIn(appContext.filesDir))
                .also {
                    sharedStore = it
                    it.startCompaction(scope)
                }
        }

    /** 記録係。置き場は記録の失敗と同じ扱いにするため、記録のたびに記録係の中で用意する。 */
    private fun recorder(appContext: Context): DeliveryRecorder =
        sharedRecorder ?: synchronized(this) {
            sharedRecorder ?: DeliveryRecorder(store = { store(appContext) }).also { sharedRecorder = it }
        }

    /** [record] を記録する。記録できなかったときはログに残し、取り消し以外の例外を投げない（[DeliveryRecorder]）。 */
    suspend fun record(context: Context, record: DeliveryRecord) {
        recorder(context.applicationContext).record(record)
    }

    /** 保持期間内の記録を、記録した順に読む（[FileDeliveryRecordStore.loadRecent]）。読めなかったときは例外を投げる。 */
    suspend fun loadRecent(context: Context, now: Long): List<DeliveryRecord> =
        store(context.applicationContext).loadRecent(now)
}
