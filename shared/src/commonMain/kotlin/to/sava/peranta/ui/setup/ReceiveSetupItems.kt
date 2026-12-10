package to.sava.peranta.ui.setup

import to.sava.peranta.net.FCM_SELF_TEST_TIMEOUT
import to.sava.peranta.net.SelfTestResult
import to.sava.peranta.net.SelfTestStatus
import to.sava.peranta.ui.SELF_TEST_RUNNING_DETAIL
import to.sava.peranta.ui.selfTestActionLabel
import to.sava.peranta.ui.selfTestPassed
import to.sava.peranta.ui.selfTestResultFact

/** 「FCM の購読」の主操作のラベル。 */
private const val RESUBSCRIBE_LABEL: String = "購読をやり直す"

/** 購読の記録が今の受信 topic を指すときの事実。記録は購読を FCM へ依頼できた時点で置くため、依頼済みと述べる。 */
private val SUBSCRIBED_DETAIL: String =
    "今の受信 topic の購読を FCM へ依頼済みです。" +
        "届くかは${ReceiveSetupSteps.referenceTo(ReceiveSetupSteps.SELF_TEST_ID)}で確かめられます。"

/** FCM で起こされない端末の受信のされ方。 */
private const val PERIODIC_ONLY_DETAIL: String =
    "FCM で起こされず、約 15 分おきの定期取得だけで受信します。省電力の状態によってはさらに遅れます。"

/** 取りに行ける設定が揃っていないときの事実と対処。 */
private const val NOT_CONFIGURED_DETAIL: String =
    "受信に必要な設定（サーバ・アクセストークン・端末名・暗号キー）が揃っていません。" +
        "設定画面の「接続設定と暗号キーを取り込む」で取り込んでください。"

/** 取りに行ける設定が揃っていないため受信テストを実行できないときの事実と対処。 */
private const val SELF_TEST_NOT_CONFIGURED_DETAIL: String =
    "受信に必要な設定が揃っていないため実行できません。先に接続設定と暗号キーを取り込んでください。"

/** Google Play 開発者サービスが無いため受信テストを実行できないときの事実。 */
private const val SELF_TEST_NO_PLAY_SERVICES_DETAIL: String =
    "この端末は FCM で起こされないため、受信テストを実行できません。"

/** 受信テストのテスト通知が届かなかったときに見直す先。 */
private val SELF_TEST_TIMEOUT_GUIDANCE: String =
    "${ReceiveSetupSteps.referenceTo(ReceiveSetupSteps.FCM_ID)}の状態、サーバの ntfy に FCM の鍵が設定されているか、" +
        "この端末の通信を確認してください。"

/** 受信テストの publish をサーバが拒んだときに見直す先。 */
private const val SELF_TEST_REJECTED_GUIDANCE: String = "アクセストークンとサーバの ACL を確認してください。"

/** 受信テストの publish でサーバに接続できなかったときに見直す先。 */
private const val SELF_TEST_PUBLISH_FAILED_GUIDANCE: String = "サーバ設定とネットワークを確認してください。"

/**
 * 端末の実状態から受信のセットアップ手順（§10.6）の [SetupItemUi] 列を組む純関数。
 * 並びは [ReceiveSetupSteps.orderedIds] に従い、番号・タイトル・説明文は同オブジェクトが単一所有する。
 * 状態と操作は呼び出し側から値と操作として渡され、この関数は状態の写し取りだけを担う。
 *
 * [fcmState] は手順「FCM の購読」の状態で、受信テストを実行できるかもこれで決まる。[selfTestStatus] は受信テストの
 * 今の状態、[onResubscribe] は購読をやり直す操作、[onRunSelfTest] は受信テストを走らせる操作。
 */
fun receiveSetupItems(
    fcmState: FcmSetupState,
    selfTestStatus: SelfTestStatus,
    onResubscribe: () -> Unit,
    onRunSelfTest: () -> Unit,
): List<SetupItemUi> =
    ReceiveSetupSteps.orderedIds.map { id ->
        when (id) {
            ReceiveSetupSteps.FCM_ID -> fcmItem(id, fcmState, onResubscribe)
            ReceiveSetupSteps.SELF_TEST_ID -> selfTestItem(id, fcmState, selfTestStatus, onRunSelfTest)
            else -> throw IllegalArgumentException("未知の受信セットアップ手順: $id")
        }
    }

/**
 * 「FCM の購読」の手順。購読をやり直す操作は、FCM で購読できる端末（[FcmSetupState.NOT_CONFIGURED] と
 * [FcmSetupState.NO_PLAY_SERVICES] 以外）で状態に依らず常設する。
 * 購読の依頼中（[FcmSetupState.SUBSCRIBING]）は未確認にとどめ、購読を終えるまでの一時的な状態を未達として
 * 警告バナー・ウィザードの完了ページ・設定のセットアップ状況へ波及させない。依頼中は動いている項目として、
 * 画面に自動再チェックを続けさせる。
 */
private fun fcmItem(id: String, state: FcmSetupState, onResubscribe: () -> Unit): SetupItemUi =
    SetupItemUi(
        id = id,
        title = ReceiveSetupSteps.titleOf(id),
        description = ReceiveSetupSteps.descriptionOf(id),
        status = fcmStatusOf(state),
        statusDetail = fcmDetailOf(state),
        action = SetupAction(label = RESUBSCRIBE_LABEL, run = onResubscribe).takeIf { canResubscribe(state) },
        inProgress = state == FcmSetupState.SUBSCRIBING,
    )

private fun fcmStatusOf(state: FcmSetupState): SetupStatus =
    when (state) {
        FcmSetupState.SUBSCRIBED -> SetupStatus.DONE
        FcmSetupState.SUBSCRIBING, FcmSetupState.NO_PLAY_SERVICES -> SetupStatus.UNKNOWN
        FcmSetupState.NOT_SUBSCRIBED -> SetupStatus.TODO
        FcmSetupState.NOT_CONFIGURED -> SetupStatus.BLOCKED
    }

private fun fcmDetailOf(state: FcmSetupState): String =
    when (state) {
        FcmSetupState.SUBSCRIBED -> SUBSCRIBED_DETAIL
        FcmSetupState.SUBSCRIBING -> "購読を依頼しています。数秒お待ちください（自動で再チェックされます）。"
        FcmSetupState.NOT_SUBSCRIBED ->
            "今の受信 topic を購読できていません。このままでは $PERIODIC_ONLY_DETAIL" +
                "「$RESUBSCRIBE_LABEL」で購読し直してください。"

        FcmSetupState.NO_PLAY_SERVICES -> "この端末には Google Play 開発者サービスがありません。$PERIODIC_ONLY_DETAIL"
        FcmSetupState.NOT_CONFIGURED -> NOT_CONFIGURED_DETAIL
    }

/** 購読をやり直せる状態か。取りに行ける設定が無い端末と、FCM を使えない端末ではやり直せない。 */
private fun canResubscribe(state: FcmSetupState): Boolean =
    state != FcmSetupState.NOT_CONFIGURED && state != FcmSetupState.NO_PLAY_SERVICES

/**
 * 受信テストの手順。取りに行ける設定が無ければ前提未達（BLOCKED）にし、実行できないためボタンを出さない。
 * Google Play 開発者サービスが無い端末は FCM で起こされず合格しようがないため、未確認にとどめてボタンを出さない。
 * それ以外は結果で状態を分け、ラベルは実行の有無で入れ替える。実行中は動いている項目として、画面に自動再チェックを
 * 続けさせる。
 */
private fun selfTestItem(
    id: String,
    fcmState: FcmSetupState,
    status: SelfTestStatus,
    onRunSelfTest: () -> Unit,
): SetupItemUi {
    val item = SetupItemUi(
        id = id,
        title = ReceiveSetupSteps.titleOf(id),
        description = ReceiveSetupSteps.descriptionOf(id),
        status = selfTestStatusOf(status),
        statusDetail = selfTestDetailOf(status),
        action = SetupAction(label = selfTestActionLabel(status), run = onRunSelfTest),
        inProgress = status == SelfTestStatus.Running,
    )
    return when (fcmState) {
        FcmSetupState.NOT_CONFIGURED -> item.copy(
            status = SetupStatus.BLOCKED,
            statusDetail = SELF_TEST_NOT_CONFIGURED_DETAIL,
            action = null,
            inProgress = false,
        )

        FcmSetupState.NO_PLAY_SERVICES -> item.copy(
            status = SetupStatus.UNKNOWN,
            statusDetail = SELF_TEST_NO_PLAY_SERVICES_DETAIL,
            action = null,
            inProgress = false,
        )

        FcmSetupState.SUBSCRIBED, FcmSetupState.SUBSCRIBING, FcmSetupState.NOT_SUBSCRIBED -> item
    }
}

private fun selfTestStatusOf(status: SelfTestStatus): SetupStatus =
    when (selfTestPassed(status)) {
        null -> SetupStatus.UNKNOWN
        true -> SetupStatus.DONE
        false -> SetupStatus.TODO
    }

private fun selfTestDetailOf(status: SelfTestStatus): String =
    when (status) {
        SelfTestStatus.NotRun -> "まだ実行していません。"
        SelfTestStatus.Running -> SELF_TEST_RUNNING_DETAIL
        is SelfTestStatus.Done -> selfTestResultDetail(status.result)
    }

/** 受信テストの結末の事実と、届かなかった・送れなかったときに見直す先。 */
private fun selfTestResultDetail(result: SelfTestResult): String =
    selfTestResultFact(result, FCM_SELF_TEST_TIMEOUT) + when (result) {
        SelfTestResult.Delivered -> ""
        SelfTestResult.Timeout -> SELF_TEST_TIMEOUT_GUIDANCE
        is SelfTestResult.PublishRejected -> SELF_TEST_REJECTED_GUIDANCE
        SelfTestResult.PublishFailed -> SELF_TEST_PUBLISH_FAILED_GUIDANCE
    }
