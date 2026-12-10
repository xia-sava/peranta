package to.sava.peranta.ui.setup

import to.sava.peranta.net.SelfTestResult
import to.sava.peranta.net.SelfTestStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReceiveSetupItemsTest {

    private fun build(
        fcmState: FcmSetupState = FcmSetupState.SUBSCRIBED,
        selfTestStatus: SelfTestStatus = SelfTestStatus.Done(SelfTestResult.Delivered, 0L),
        onResubscribe: () -> Unit = {},
        onRunSelfTest: () -> Unit = {},
    ): List<SetupItemUi> = receiveSetupItems(
        fcmState = fcmState,
        selfTestStatus = selfTestStatus,
        onResubscribe = onResubscribe,
        onRunSelfTest = onRunSelfTest,
    )

    private fun List<SetupItemUi>.byId(id: String): SetupItemUi = first { it.id == id }

    private fun fcmItem(state: FcmSetupState): SetupItemUi = build(fcmState = state).byId(ReceiveSetupSteps.FCM_ID)

    private fun selfTestItem(state: FcmSetupState, status: SelfTestStatus): SetupItemUi =
        build(fcmState = state, selfTestStatus = status).byId(ReceiveSetupSteps.SELF_TEST_ID)

    /** FCM で購読できる端末の状態（購読をやり直せる状態）。 */
    private val subscribableStates = listOf(
        FcmSetupState.SUBSCRIBED,
        FcmSetupState.SUBSCRIBING,
        FcmSetupState.NOT_SUBSCRIBED,
    )

    /** 受信テストの結末を一通り並べた状態。 */
    private val selfTestStatuses = listOf(
        SelfTestStatus.NotRun,
        SelfTestStatus.Running,
        SelfTestStatus.Done(SelfTestResult.Delivered, 0L),
        SelfTestStatus.Done(SelfTestResult.Timeout, 0L),
        SelfTestStatus.Done(SelfTestResult.PublishRejected(403), 0L),
        SelfTestStatus.Done(SelfTestResult.PublishFailed, 0L),
    )

    /** 手順は必ず ReceiveSetupSteps.orderedIds の順で並ぶ（番号が index+1 由来のため）。 */
    @Test
    fun itemsFollowOrderedIds() {
        FcmSetupState.entries.forEach { state ->
            assertEquals(ReceiveSetupSteps.orderedIds, build(fcmState = state).map { it.id }, "state=$state")
        }
    }

    /** タイトルと説明文は ReceiveSetupSteps から取り、この関数では二重所有しない。 */
    @Test
    fun titleAndDescriptionComeFromSteps() {
        build().forEach { item ->
            assertEquals(ReceiveSetupSteps.titleOf(item.id), item.title)
            assertEquals(ReceiveSetupSteps.descriptionOf(item.id), item.description)
        }
    }

    /**
     * FCM の購読の状態は、購読済みで済、依頼中と Google Play 開発者サービスなしで未確認、突き合わせが止まって
     * 購読できていなければ未達（✗）、取りに行ける設定が無ければ前提未達に写る。
     */
    @Test
    fun fcmStatusFollowsSetupState() {
        mapOf(
            FcmSetupState.SUBSCRIBED to SetupStatus.DONE,
            FcmSetupState.SUBSCRIBING to SetupStatus.UNKNOWN,
            FcmSetupState.NOT_SUBSCRIBED to SetupStatus.TODO,
            FcmSetupState.NO_PLAY_SERVICES to SetupStatus.UNKNOWN,
            FcmSetupState.NOT_CONFIGURED to SetupStatus.BLOCKED,
        ).forEach { (state, status) -> assertEquals(status, fcmItem(state).status, "state=$state") }
    }

    /**
     * 記録が今の受信 topic を指すときは、購読を FCM へ依頼済みである事実にとどめ（記録は依頼できた時点で置くため）、
     * 届くかは手順2「受信テスト」で確かめられることを示す。
     */
    @Test
    fun subscribedDetailSaysRequestedAndPointsAtSelfTest() {
        assertEquals(
            "今の受信 topic の購読を FCM へ依頼済みです。届くかは手順2「受信テスト」で確かめられます。",
            fcmItem(FcmSetupState.SUBSCRIBED).statusDetail,
        )
    }

    /** 購読の依頼中は、購読を依頼している事実を示す。 */
    @Test
    fun subscribingDetailSaysSubscriptionRequested() {
        assertEquals(
            "購読を依頼しています。数秒お待ちください（自動で再チェックされます）。",
            fcmItem(FcmSetupState.SUBSCRIBING).statusDetail,
        )
    }

    /** Google Play 開発者サービスが無い端末では、定期取得だけで受信して遅れうることを示す。 */
    @Test
    fun noPlayServicesDetailExplainsPeriodicOnlyReceive() {
        assertEquals(
            "この端末には Google Play 開発者サービスがありません。" +
                "FCM で起こされず、約 15 分おきの定期取得だけで受信します。省電力の状態によってはさらに遅れます。",
            fcmItem(FcmSetupState.NO_PLAY_SERVICES).statusDetail,
        )
    }

    /** 購読できていないときは、定期取得だけになる影響と、購読をやり直す操作を示す。 */
    @Test
    fun notSubscribedDetailPointsAtResubscribe() {
        val detail = assertNotNull(fcmItem(FcmSetupState.NOT_SUBSCRIBED).statusDetail)
        assertTrue(detail.contains("定期取得だけで受信します"), detail)
        assertTrue(detail.contains("「購読をやり直す」"), detail)
    }

    /** 取りに行ける設定が無いときは、接続設定と暗号キーの取り込みを促す。 */
    @Test
    fun notConfiguredDetailPointsAtPairingImport() {
        val detail = assertNotNull(fcmItem(FcmSetupState.NOT_CONFIGURED).statusDetail)
        assertTrue(detail.contains("「接続設定と暗号キーを取り込む」"), detail)
    }

    /** 購読をやり直す操作は、FCM で購読できる端末では状態に依らず常設し、押すと onResubscribe を呼ぶ。 */
    @Test
    fun resubscribeActionIsAlwaysPresentWhenSubscribable() {
        subscribableStates.forEach { state ->
            var resubscribed = false
            val action = assertNotNull(
                build(fcmState = state, onResubscribe = { resubscribed = true }).byId(ReceiveSetupSteps.FCM_ID).action,
                "state=$state",
            )
            assertEquals("購読をやり直す", action.label)
            action.run()
            assertTrue(resubscribed, "state=$state")
        }
    }

    /** 取りに行ける設定が無い端末と、Google Play 開発者サービスが無い端末では購読をやり直す操作を出さない。 */
    @Test
    fun resubscribeActionIsAbsentWhenNotSubscribable() {
        listOf(FcmSetupState.NOT_CONFIGURED, FcmSetupState.NO_PLAY_SERVICES).forEach { state ->
            assertNull(fcmItem(state).action, "state=$state")
        }
    }

    /** 受信テストは、取りに行ける設定が無ければ実行の結果に依らず前提未達で、設定の取り込みを促し、ボタンを出さない。 */
    @Test
    fun selfTestIsBlockedWithoutButtonWhenNotConfigured() {
        selfTestStatuses.forEach { status ->
            val item = selfTestItem(FcmSetupState.NOT_CONFIGURED, status)
            assertEquals(SetupStatus.BLOCKED, item.status, "status=$status")
            assertNull(item.action, "status=$status")
            assertEquals(
                "受信に必要な設定が揃っていないため実行できません。先に接続設定と暗号キーを取り込んでください。",
                item.statusDetail,
            )
        }
    }

    /** FCM の購読は、依頼中のときだけ動いている項目として扱う（画面が自動再チェックを続ける）。 */
    @Test
    fun fcmIsInProgressOnlyWhileSubscribing() {
        FcmSetupState.entries.forEach { state ->
            assertEquals(state == FcmSetupState.SUBSCRIBING, fcmItem(state).inProgress, "state=$state")
        }
    }

    /**
     * 受信テストは、FCM で購読できる端末で実行中のときだけ動いている項目として扱う。実行できない端末（設定なし・
     * Google Play 開発者サービスなし）では、実行中の状態が残っていても動いている項目にしない。
     */
    @Test
    fun selfTestIsInProgressOnlyWhileRunningOnSubscribableDevice() {
        FcmSetupState.entries.forEach { state ->
            selfTestStatuses.forEach { status ->
                val expected = state in subscribableStates && status == SelfTestStatus.Running
                assertEquals(expected, selfTestItem(state, status).inProgress, "state=$state status=$status")
            }
        }
    }

    /** Google Play 開発者サービスが無い端末では、受信テストは合格しようがないため未確認にとどめ、ボタンを出さない。 */
    @Test
    fun selfTestIsUnknownWithoutButtonWhenNoPlayServices() {
        selfTestStatuses.forEach { status ->
            val item = selfTestItem(FcmSetupState.NO_PLAY_SERVICES, status)
            assertEquals(SetupStatus.UNKNOWN, item.status, "status=$status")
            assertNull(item.action, "status=$status")
            assertEquals("この端末は FCM で起こされないため、受信テストを実行できません。", item.statusDetail)
        }
    }

    /** FCM で購読できる端末では、受信テストは結果で状態を分け、ラベルは未実行「テスト実行」/実行後「再実行」に変わる。 */
    @Test
    fun selfTestStatusAndLabelReflectResult() {
        subscribableStates.forEach { state ->
            val notRun = selfTestItem(state, SelfTestStatus.NotRun)
            assertEquals(SetupStatus.UNKNOWN, notRun.status, "state=$state")
            assertEquals("テスト実行", notRun.action?.label)
            assertEquals("まだ実行していません。", notRun.statusDetail)

            val delivered = selfTestItem(state, SelfTestStatus.Done(SelfTestResult.Delivered, 0L))
            assertEquals(SetupStatus.DONE, delivered.status, "state=$state")
            assertEquals("再実行", delivered.action?.label)

            val failed = selfTestItem(state, SelfTestStatus.Done(SelfTestResult.Timeout, 0L))
            assertEquals(SetupStatus.TODO, failed.status, "state=$state")
        }
    }

    /** 受信テストのボタンを押すと onRunSelfTest を呼ぶ。 */
    @Test
    fun selfTestActionRunsSelfTest() {
        var ran = false
        build(onRunSelfTest = { ran = true }).byId(ReceiveSetupSteps.SELF_TEST_ID).action!!.run()
        assertTrue(ran)
    }

    /**
     * 届かなかったときは、Android の待ち時間（FCM で起こされた取得を待つ 10 秒）を出し、手順1「FCM の購読」・
     * サーバの FCM の鍵・端末の通信を見直すよう案内する。
     */
    @Test
    fun timeoutDetailPointsAtFcmSubscriptionServerKeyAndNetwork() {
        assertEquals(
            "テスト通知を送信しましたが、10 秒以内に届きませんでした。" +
                "手順1「FCM の購読」の状態、サーバの ntfy に FCM の鍵が設定されているか、この端末の通信を確認してください。",
            selfTestItem(FcmSetupState.SUBSCRIBED, SelfTestStatus.Done(SelfTestResult.Timeout, 0L)).statusDetail,
        )
    }

    /** サーバが publish を拒んだときは、アクセストークンとサーバの ACL を見直すよう案内する。 */
    @Test
    fun publishRejectedDetailPointsAtTokenAndAcl() {
        assertEquals(
            "サーバが送信を拒否しました（HTTP 403）。アクセストークンとサーバの ACL を確認してください。",
            selfTestItem(FcmSetupState.SUBSCRIBED, SelfTestStatus.Done(SelfTestResult.PublishRejected(403), 0L))
                .statusDetail,
        )
    }

    /** サーバに接続できなかったときは、サーバ設定とネットワークを見直すよう案内する。 */
    @Test
    fun publishFailedDetailPointsAtServerAndNetwork() {
        assertEquals(
            "サーバに接続できませんでした。サーバ設定とネットワークを確認してください。",
            selfTestItem(FcmSetupState.SUBSCRIBED, SelfTestStatus.Done(SelfTestResult.PublishFailed, 0L)).statusDetail,
        )
    }

    /** どの状態の事実記述も、ntfy アプリや存在しない手順を指さない。 */
    @Test
    fun detailsNeverMentionNtfyAppOrRemovedSteps() {
        FcmSetupState.entries.forEach { state ->
            selfTestStatuses.forEach { status ->
                build(fcmState = state, selfTestStatus = status).forEach { item ->
                    val detail = item.statusDetail.orEmpty()
                    assertFalse(detail.contains("ntfy アプリ"), "state=$state status=$status: $detail")
                    assertFalse(detail.contains("UnifiedPush"), "state=$state status=$status: $detail")
                    assertFalse(Regex("手順[3-9]").containsMatchIn(detail), "state=$state status=$status: $detail")
                }
            }
        }
    }

    /** オールグリーンでも全手順に主操作が残り、動いている項目は無い（常設性）。 */
    @Test
    fun allGreenStillKeepsActions() {
        build(
            fcmState = FcmSetupState.SUBSCRIBED,
            selfTestStatus = SelfTestStatus.Done(SelfTestResult.Delivered, 0L),
        ).forEach { item ->
            assertTrue(item.action != null || item.aids.isNotEmpty(), "手順 ${item.id} に操作が残っていない")
            assertFalse(item.inProgress, "手順 ${item.id} が動いている項目になっている")
        }
    }
}
