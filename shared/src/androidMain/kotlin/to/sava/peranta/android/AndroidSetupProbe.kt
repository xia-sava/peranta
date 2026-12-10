package to.sava.peranta.android

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.os.UserManager
import android.provider.Settings
import co.touchlab.kermit.Logger
import to.sava.peranta.ui.setup.FcmSetupState

/**
 * 受信・送信のセットアップに要する Android 実環境の判定・操作・素材を一手に持つ。
 * PackageManager / PowerManager / NotificationManager / FCM の購読への実アクセスと、
 * 「直す」で起動するシステム設定 Intent の段階フォールバックをここへ集約し、上位の画面や
 * 動作チェックはこの結果と操作だけを使う。権限系の案内手順文もここが所有する。
 */
class AndroidSetupProbe(context: Context) {

    private val appContext = context.applicationContext
    private val log = Logger.withTag("SetupProbe")
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)
    private val userManager = appContext.getSystemService(UserManager::class.java)

    /** 受信のセットアップの手順「FCM の購読」の状態（§10.6）。 */
    suspend fun fcmSetupState(): FcmSetupState = PerantaFcm.setupState(appContext)

    /** 通知へのアクセス（NotificationListener）が許可されているか。 */
    fun nlsGranted(): Boolean {
        val component = ComponentName(appContext, PerantaNotificationListenerService::class.java)
        return notificationManager.isNotificationListenerAccessGranted(component)
    }

    /** このアプリがバッテリー最適化から除外されているか。 */
    fun selfBatteryIgnored(): Boolean =
        powerManager.isIgnoringBatteryOptimizations(appContext.packageName)

    /** SMS 受信権限が許可されているか。 */
    fun smsGranted(): Boolean =
        appContext.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /** このアプリの通知表示が有効か。 */
    fun notificationsEnabled(): Boolean =
        notificationManager.areNotificationsEnabled()

    /** この端末に仕事用プロファイル（自ユーザーとは別のプロファイル）があるか（§3.1）。 */
    fun hasWorkProfile(): Boolean =
        (userManager?.userProfiles?.size ?: 1) > 1

    /** FCM の購読をやり直す（§10.6）。終わりは待たない。 */
    fun resubscribeFcm() {
        PerantaFcm.resubscribe(appContext)
    }

    /** 自己疎通テストを開始する。 */
    fun startSelfTest() {
        PerantaSelfTest.start(appContext)
    }

    /** 通知へのアクセスの設定画面を開く。 */
    fun openNls() {
        val component = ComponentName(appContext, PerantaNotificationListenerService::class.java)
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component.flattenToString())
        startFirstResolvable(detail, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), appDetailsIntent(), genericSettingsIntent())
    }

    /** このアプリのバッテリー最適化除外を要求する。 */
    fun requestIgnoreSelfBattery() {
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri())
        startFirstResolvable(request, batteryOptimizationListIntent(), appDetailsIntent(), genericSettingsIntent())
    }

    /** このアプリの通知設定を開く。 */
    fun openAppNotificationSettings() {
        val settings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
        startFirstResolvable(settings, appDetailsIntent(), genericSettingsIntent())
    }

    /** このアプリのアプリ情報画面を開く（権限変更へ誘導）。 */
    fun openAppDetailsSettings() {
        startFirstResolvable(appDetailsIntent(), genericSettingsIntent())
    }

    private fun appDetailsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri())

    private fun batteryOptimizationListIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    private fun genericSettingsIntent(): Intent = Intent(Settings.ACTION_SETTINGS)

    private fun packageUri(): Uri = Uri.fromParts("package", appContext.packageName, null)

    /**
     * 候補 Intent を順に起動し、最初に解決できたものを使う（§10.5 のフォールバック）。
     * OEM で目的の設定画面が解決できない場合に備え、汎用の設定画面まで段階的に降格する。
     */
    private fun startFirstResolvable(vararg candidates: Intent) {
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                appContext.startActivity(intent)
                return
            } catch (error: ActivityNotFoundException) {
                log.w(error) { "settings intent not resolvable: ${intent.action}" }
            }
        }
        log.w { "no settings activity resolved for any candidate" }
    }

    companion object {
        /** SMS 権限を許可へ変更する手順（アプリ情報画面へ飛ばすだけでは分かりにくいため案内する）。 */
        const val SMS_FIX_GUIDANCE: String =
            "アプリ情報画面が開きます。「権限」から「SMS」を選んで許可に変更し、この画面に戻ってください。"

        /**
         * 通知へのアクセスが選べない状態の解き方。Android 13 以降、ストア以外から入れたアプリには
         * この権限の付与自体が伏せられ、設定画面へ飛ばしても操作できないまま戻ることになる。
         */
        const val RESTRICTED_SETTINGS_GUIDANCE: String =
            "選択できない状態（グレー表示）のときは、アプリ情報画面のメニューから" +
                "「制限付き設定を許可」を選んでから、もう一度お試しください。"
    }
}
