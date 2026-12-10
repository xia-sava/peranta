package to.sava.peranta.android

import to.sava.peranta.ui.HealthReportSection
import to.sava.peranta.ui.setup.ReceiveSetupSteps

/** 受信経路の計測の表示のうち、FCM の購読の区切りの見出し。 */
private const val FCM_SUBSCRIPTION_HEADING: String = "FCM の購読"

/** Google Play 開発者サービスが無い端末の、FCM の購読の区切りの行。 */
private const val PLAY_SERVICES_ABSENT_LINE: String =
    "Google Play 開発者サービス: なし（FCM で起こされず、定期取得だけで受信する）"

/** 購読の記録が無い・別の topic を指すときに添える文。UnifiedPush の登録し直しでエンドポイントが払い出され、購読の突き合わせが走る。 */
private val FCM_RESUBSCRIBE_GUIDANCE: String =
    "受信のセットアップ ${ReceiveSetupSteps.referenceTo(ReceiveSetupSteps.UNIFIED_PUSH_ID)}で登録し直すと、購読をやり直します。"

/** 購読済みの記録と、購読すべき topic との照合（§3.2「FCM の購読」）。 */
internal enum class FcmRecordCheck {
    /** 記録が購読すべき topic を指している（購読を終えた、または依頼済み）。 */
    MATCHES,

    /** 記録が別の topic を指している。 */
    DIFFERS,

    /** 記録が無い。 */
    ABSENT,

    /** 記録を読めなかった。 */
    UNREADABLE,
}

/** 購読すべき topic [desired] と、記録にある topic [recorded] を照合する。 */
internal fun fcmRecordCheckOf(desired: String, recorded: String?): FcmRecordCheck = when (recorded) {
    null -> FcmRecordCheck.ABSENT
    desired -> FcmRecordCheck.MATCHES
    else -> FcmRecordCheck.DIFFERS
}

/** 登録し直すと購読をやり直す旨を添える照合の結果。 */
private val RESUBSCRIBE_RECORD_CHECKS = setOf(FcmRecordCheck.DIFFERS, FcmRecordCheck.ABSENT)

/** 動作チェックの受信経路の計測に出す FCM の購読の状態（§10.5）。 */
internal sealed interface FcmSubscriptionStatus {

    /** 取りに行ける設定が揃っているが、Google Play 開発者サービスが無く、FCM で起こされない（定期取得だけで受信する）。 */
    data object Unavailable : FcmSubscriptionStatus

    /** 取りに行ける設定が揃っておらず、購読すべき topic が無い。 */
    data object NotConfigured : FcmSubscriptionStatus

    /**
     * Google Play 開発者サービスがあり、購読すべき topic がある（FCM を使う端末）。[record] は記録との照合、
     * [autoInitEnabled] はトークンの自動の初期化が有効か（読めなかったときは null）。
     */
    data class Expected(val record: FcmRecordCheck, val autoInitEnabled: Boolean?) : FcmSubscriptionStatus
}

/**
 * FCM の購読の状態 [status] を、受信経路の計測の表示の 1 区切りにする（§10.5）。合否は付けず、Google Play 開発者
 * サービスの有無・購読の記録の照合・トークンの自動の初期化の状態を並べる。記録が無い・別の topic を指すときは、
 * 受信のセットアップで登録し直すと購読をやり直す旨を添える。topic は出さない。
 *
 * Google Play 開発者サービスが無い端末（[FcmSubscriptionStatus.Unavailable]）では、FCM で起こされず定期取得だけで
 * 受信する旨の 1 行だけを出す。購読すべき topic が無い端末（[FcmSubscriptionStatus.NotConfigured]）では null を返す。
 * このとき受信経路の計測の表示そのものを出さない。
 */
internal fun fcmSubscriptionSection(status: FcmSubscriptionStatus): HealthReportSection? = when (status) {
    FcmSubscriptionStatus.NotConfigured -> null
    FcmSubscriptionStatus.Unavailable -> HealthReportSection(
        heading = FCM_SUBSCRIPTION_HEADING,
        lines = listOf(PLAY_SERVICES_ABSENT_LINE),
    )
    is FcmSubscriptionStatus.Expected -> HealthReportSection(
        heading = FCM_SUBSCRIPTION_HEADING,
        lines = listOfNotNull(
            "Google Play 開発者サービス: あり",
            "購読の記録: ${recordState(status.record)}",
            "トークンの自動の初期化: ${autoInitState(status.autoInitEnabled)}",
            FCM_RESUBSCRIBE_GUIDANCE.takeIf { status.record in RESUBSCRIBE_RECORD_CHECKS },
        ),
    )
}

private fun recordState(record: FcmRecordCheck): String = when (record) {
    FcmRecordCheck.MATCHES -> "今の受信 topic の購読を依頼済み"
    FcmRecordCheck.DIFFERS -> "今の受信 topic と違う"
    FcmRecordCheck.ABSENT -> "なし"
    FcmRecordCheck.UNREADABLE -> "読めませんでした"
}

private fun autoInitState(enabled: Boolean?): String = when (enabled) {
    true -> "有効"
    false -> "無効"
    null -> "確認できませんでした"
}
