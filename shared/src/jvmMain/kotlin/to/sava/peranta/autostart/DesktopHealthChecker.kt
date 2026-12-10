package to.sava.peranta.autostart

import to.sava.peranta.DesktopSelfTest
import to.sava.peranta.net.SELF_TEST_TIMEOUT
import to.sava.peranta.net.SelfTestResult
import to.sava.peranta.net.SelfTestStatus
import to.sava.peranta.ui.HealthCheckItem
import to.sava.peranta.ui.HealthCheckState
import to.sava.peranta.ui.HealthChecker
import to.sava.peranta.ui.SELF_TEST_RUNNING_DETAIL
import to.sava.peranta.ui.selfTestActionLabel
import to.sava.peranta.ui.selfTestPassed
import to.sava.peranta.ui.selfTestResultFact

/**
 * 動作チェックにおけるサーバ経由の受信テスト項目の id（§10.5）。受信のセットアップの手順の id
 * （[to.sava.peranta.ui.setup.ReceiveSetupSteps.orderedIds]）と重ねない。重なると、警告バナーの誘導先と設定の
 * セットアップ状況の集計で、Desktop の項目が受信のセットアップの手順として扱われる。
 */
const val RECEIVE_SELF_TEST_ID: String = "desktop-receive-self-test"

/**
 * Desktop の動作チェック（§10.5）。点検項目はログオン時自動起動（§3.3）と
 * サーバ経由の受信テスト（§10.5）。配布物でない開発実行では自動起動を扱えないため、
 * その項目は対象外（画面に出さない）とする。
 *
 * [selfTest] は「今この瞬間、正常稼働中の受信機」を返すプロバイダ。[check] は毎回使い捨て
 * 生成される（呼び出し側は値でなくラムダで受け、実行時点の受信機実体を読む）。
 */
class DesktopHealthChecker(
    private val autoStart: AutoStartManager,
    private val selfTest: () -> DesktopSelfTest? = { null },
) : HealthChecker {

    override suspend fun check(): List<HealthCheckItem> = listOf(autoStartItem(), selfTestItem())

    private fun autoStartItem(): HealthCheckItem = when (autoStart.status()) {
        AutoStartStatus.NOT_SUPPORTED -> HealthCheckItem(
            id = "autostart",
            label = "ログオン時の自動起動",
            state = HealthCheckState.NOT_APPLICABLE,
        )

        AutoStartStatus.ENABLED -> HealthCheckItem(
            id = "autostart",
            label = "ログオン時の自動起動",
            state = HealthCheckState.PASS,
            detail = "サインイン時にトレイ常駐で自動起動します。",
            fixLabel = "解除する",
            onFix = { autoStart.disable() },
        )

        AutoStartStatus.DISABLED -> HealthCheckItem(
            id = "autostart",
            label = "ログオン時の自動起動",
            state = HealthCheckState.FAILING,
            detail = "サインイン後すぐ受信を始めるには自動起動を登録してください。",
            fixLabel = "登録する",
            onFix = { check(autoStart.enable()) { "自動起動の登録に失敗しました。しばらくしてから再試行してください。" } },
        )
    }

    /**
     * サーバ経由の受信テスト（§10.5）。受信機が未稼働（設定不足・エラー停止）なら実行できない理由を
     * INFO で示す。稼働中なら probe の現在状態を写し、実行ボタンは状態に依らず常設する。
     */
    private fun selfTestItem(): HealthCheckItem {
        val handle = selfTest() ?: return HealthCheckItem(
            id = RECEIVE_SELF_TEST_ID,
            label = "サーバ経由の受信テスト",
            state = HealthCheckState.INFO,
            detail = "受信を開始していないため実行できません。" +
                "設定（サーバ・アクセストークン・端末名・暗号キー）を確認してください。",
        )
        val status = handle.selfTestStatus.value
        return HealthCheckItem(
            id = RECEIVE_SELF_TEST_ID,
            label = "サーバ経由の受信テスト",
            state = selfTestStateOf(status),
            detail = selfTestDetailOf(status),
            fixLabel = selfTestActionLabel(status),
            onFix = handle::startSelfTest,
        )
    }
}

/** [SelfTestStatus] から動作チェックの合否状態への写像。実行中・未実行は情報表示に留める。 */
private fun selfTestStateOf(status: SelfTestStatus): HealthCheckState = when (selfTestPassed(status)) {
    null -> HealthCheckState.INFO
    true -> HealthCheckState.PASS
    false -> HealthCheckState.FAILING
}

/** [SelfTestStatus] の状態説明文。 */
private fun selfTestDetailOf(status: SelfTestStatus): String = when (status) {
    SelfTestStatus.NotRun ->
        "まだ実行していません。テスト通知を自分宛にサーバ経由で送り、実際に受信できるかを確認します。"
    SelfTestStatus.Running -> SELF_TEST_RUNNING_DETAIL
    is SelfTestStatus.Done -> selfTestResultDetail(status.result)
}

/** [SelfTestResult] の結末ごとの事実記述と対処案内。 */
private fun selfTestResultDetail(result: SelfTestResult): String =
    selfTestResultFact(result, SELF_TEST_TIMEOUT) + when (result) {
        SelfTestResult.Delivered -> ""
        SelfTestResult.Timeout -> "ネットワークと購読接続の状態を確認して再実行してください。"
        is SelfTestResult.PublishRejected -> "アクセストークンとサーバ設定を確認してください。"
        SelfTestResult.PublishFailed -> "サーバ設定とネットワークを確認してください。"
    }
