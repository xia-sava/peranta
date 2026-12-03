package to.sava.peranta.android

import android.content.Context
import android.os.Build
import kotlinx.coroutines.withContext
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.ui.HealthCheckItem
import to.sava.peranta.ui.HealthCheckState
import to.sava.peranta.ui.HealthChecker
import to.sava.peranta.ui.HealthReport
import to.sava.peranta.ui.deliveryReport
import to.sava.peranta.ui.receiveSetupHealthItems

/** 省電力設定へ直接誘導できず案内のみを出すメーカー（AQUOS の SHARP など）。 */
private val OEM_POWER_SAVE_MANUFACTURERS = setOf("SHARP")

/**
 * Android 端末の動作チェック（§10.5）を、現在の設定に応じた条件で組み立てる。
 * 権限・省電力除外の実判定と「直す」操作・素材は [AndroidSetupProbe] に委ね、結果を [HealthCheckItem] に写す。
 * UnifiedPush 系は受信のセットアップ手順（[AndroidReceiveSetupProvider]）を診断項目へ変換し、
 * 修復手段は持たず [onOpenReceiveSetup] で受信のセットアップ画面へ誘導するだけにする。
 * 合否を持たない受信経路の計測（FCM の購読の状態を含む）は、項目とは別に [reports] で返す。
 */
class AndroidHealthChecker(
    context: Context,
    private val onOpenReceiveSetup: () -> Unit,
    private val onRequestCompanionAssociation: () -> Unit = {},
) : HealthChecker {

    private val appContext = context.applicationContext
    private val probe = AndroidSetupProbe(appContext)
    private val receiveSetupProvider = AndroidReceiveSetupProvider(appContext)

    override suspend fun check(): List<HealthCheckItem> {
        val config = androidConfigRepository(appContext).load()
        return buildList {
            if (config.sendEnabled) {
                add(notificationListenerItem())
                companionAssociationItem()?.let { add(it) }
                add(selfBatteryItem())
                if (config.smsDirectReceive) {
                    add(smsPermissionItem())
                }
                workProfileItem(config)?.let { add(it) }
            }
            if (config.isReadyForUnifiedPushReceive) {
                addAll(receiveSetupHealthItems(receiveSetupProvider.items(), onOpenReceiveSetup))
            }
            if (displaysNotifications(config)) {
                add(postNotificationsItem())
            }
            oemGuidanceItem()?.let { add(it) }
        }
    }

    /**
     * 合否を持たない受信経路の計測（§10.5）。FCM の購読の状態（[fcmSubscriptionSection]）と、届き方の記録の集計を
     * 並べる。FCM を使う端末（Google Play 開発者サービスがあり、取りに行ける設定が揃っている）でだけ返し、それ以外では
     * 空を返す。記録を読めなかったときの扱いは [deliveryReport] が持つ。
     * 記録の読み込みと集計は、画面のスレッドを止めないよう [ioDispatcher] で行う。
     */
    suspend fun reports(): List<HealthReport> {
        val subscription = fcmSubscriptionSection(PerantaFcm.subscriptionStatus(appContext)) ?: return emptyList()
        val report = withContext(ioDispatcher) {
            deliveryReport(
                now = nowEpochMillis(),
                statusSections = listOf(subscription),
                loadRecords = { now -> PerantaDeliveryRecords.loadRecent(appContext, now) },
            )
        }
        return listOf(report)
    }

    /** 受信して通知を表示する端末か（受信設定が揃っている）。送信端末もエラー通知・受信通知を表示する。 */
    private fun displaysNotifications(config: PerantaConfig): Boolean =
        config.isReadyForUnifiedPushReceive

    private fun notificationListenerItem(): HealthCheckItem {
        val granted = probe.nlsGranted()
        return HealthCheckItem(
            id = "nls",
            label = "通知へのアクセス",
            state = if (granted) HealthCheckState.PASS else HealthCheckState.FAILING,
            detail = if (granted) {
                null
            } else {
                "通知を捕捉して転送するには通知へのアクセスを許可してください。" +
                    AndroidSetupProbe.RESTRICTED_SETTINGS_GUIDANCE
            },
            fixLabel = if (granted) null else "権限を許可",
            onFix = if (granted) null else probe::openNls,
        )
    }

    /**
     * コンパニオン機器の登録（[CompanionAssociation]）。登録が要らない Android バージョンでは項目を出さない。
     * 未登録でも大半の通知は本文まで転送できるため、失敗ではなく情報として出す。
     * OS 更新でこの条件が生じた端末（設定当時は不要だった端末）へ気づかせる役割も持つ。
     */
    private fun companionAssociationItem(): HealthCheckItem? {
        if (!CompanionAssociation.isRequired()) return null
        val associated = CompanionAssociation.isAssociated(appContext)
        return HealthCheckItem(
            id = "companion",
            label = "PC とのペア登録",
            state = if (associated) HealthCheckState.PASS else HealthCheckState.INFO,
            detail = if (associated) {
                null
            } else {
                "未登録のあいだは、一部の通知でメッセージの本文を転送できません。" +
                    "PC とセットで使う機器として登録すると本文もそのまま送れます。"
            },
            fixLabel = if (associated) null else "登録する",
            onFix = if (associated) null else onRequestCompanionAssociation,
        )
    }

    private fun selfBatteryItem(): HealthCheckItem {
        val ignoring = probe.selfBatteryIgnored()
        return HealthCheckItem(
            id = "self-battery",
            label = "バッテリー最適化の除外",
            state = if (ignoring) HealthCheckState.PASS else HealthCheckState.FAILING,
            detail = if (ignoring) null else "バックグラウンドで通知を取りこぼさないよう最適化から除外してください。",
            fixLabel = if (ignoring) null else "設定を開く",
            onFix = if (ignoring) null else probe::requestIgnoreSelfBattery,
        )
    }

    private fun smsPermissionItem(): HealthCheckItem {
        val granted = probe.smsGranted()
        return HealthCheckItem(
            id = "sms",
            label = "SMS の受信",
            state = if (granted) HealthCheckState.PASS else HealthCheckState.FAILING,
            detail = if (granted) null else "SMS を直接受信して転送するには SMS 受信を許可してください。",
            fixLabel = if (granted) null else "設定を開く",
            onFix = if (granted) null else probe::openAppDetailsSettings,
            fixGuidance = if (granted) null else AndroidSetupProbe.SMS_FIX_GUIDANCE,
        )
    }

    private fun postNotificationsItem(): HealthCheckItem {
        val enabled = probe.notificationsEnabled()
        return HealthCheckItem(
            id = "post-notifications",
            label = "通知の表示",
            state = if (enabled) HealthCheckState.PASS else HealthCheckState.FAILING,
            detail = if (enabled) null else "受信した通知を表示するにはこのアプリの通知を有効にしてください。",
            fixLabel = if (enabled) null else "設定を開く",
            onFix = if (enabled) null else probe::openAppNotificationSettings,
        )
    }

    /**
     * 仕事用プロファイルの通知の扱い（§3.1）。プロファイルを持たない端末では項目を出さない。
     * 既定では転送しないため、通知が届かないことを不調と取り違えないよう、設定の場所を添えて情報として出す。
     */
    private fun workProfileItem(config: PerantaConfig): HealthCheckItem? {
        if (!probe.hasWorkProfile()) return null
        val forwarding = config.forwardWorkProfileNotifications
        return HealthCheckItem(
            id = "work-profile",
            label = "仕事用プロファイルの通知",
            state = if (forwarding) HealthCheckState.PASS else HealthCheckState.INFO,
            detail = if (forwarding) {
                null
            } else {
                "この端末には仕事用プロファイルがあり、そちらの通知は転送していません。" +
                    "転送するには設定の「仕事用プロファイルの通知も転送する」を ON にしてください。"
            },
        )
    }

    private fun oemGuidanceItem(): HealthCheckItem? {
        if (Build.MANUFACTURER.uppercase() !in OEM_POWER_SAVE_MANUFACTURERS) {
            return null
        }
        return HealthCheckItem(
            id = "oem-power-save",
            label = "端末独自の省電力設定",
            state = HealthCheckState.INFO,
            detail = "この端末（${Build.MANUFACTURER}）には独自の省電力機能があります。" +
                "受信が遅れる場合は端末の設定で Peranta と ntfy を省電力の対象外にしてください。",
        )
    }
}
