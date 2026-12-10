package to.sava.peranta.ui

import to.sava.peranta.net.SelfTestResult
import to.sava.peranta.net.SelfTestStatus
import to.sava.peranta.ui.setup.FcmSetupState
import to.sava.peranta.ui.setup.ReceiveSetupSteps
import to.sava.peranta.ui.setup.SetupItemUi
import to.sava.peranta.ui.setup.SetupStatus
import to.sava.peranta.ui.setup.receiveSetupItems
import to.sava.peranta.ui.shell.ShellDestination
import to.sava.peranta.ui.shell.setupBannerTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReceiveSetupHealthItemsTest {

    private fun setupItem(
        id: String = ReceiveSetupSteps.FCM_ID,
        status: SetupStatus,
        statusDetail: String? = null,
    ): SetupItemUi =
        SetupItemUi(
            id = id,
            title = ReceiveSetupSteps.titleOf(id),
            description = ReceiveSetupSteps.descriptionOf(id),
            status = status,
            statusDetail = statusDetail,
        )

    private fun convert(item: SetupItemUi, onOpenSetup: () -> Unit = {}): HealthCheckItem =
        receiveSetupHealthItems(listOf(item), onOpenSetup).single()

    /** 受信のセットアップの手順を、FCM の購読の状態 [fcmState] で組んで診断項目にする（受信テストは合格済み）。 */
    private fun healthItemsFor(fcmState: FcmSetupState): List<HealthCheckItem> =
        receiveSetupHealthItems(
            receiveSetupItems(
                fcmState = fcmState,
                selfTestStatus = SelfTestStatus.Done(SelfTestResult.Delivered, 0L),
                onResubscribe = {},
                onRunSelfTest = {},
            ),
            onOpenSetup = {},
        )

    /** 各 SetupStatus は既存の診断状態へ写る（TODO/BLOCKED は不合格、UNKNOWN は情報、DONE は合格）。 */
    @Test
    fun statusMappingCoversAllStatuses() {
        val expected = mapOf(
            SetupStatus.DONE to HealthCheckState.PASS,
            SetupStatus.TODO to HealthCheckState.FAILING,
            SetupStatus.BLOCKED to HealthCheckState.FAILING,
            SetupStatus.UNKNOWN to HealthCheckState.INFO,
        )
        expected.forEach { (status, state) ->
            assertEquals(state, convert(setupItem(status = status)).state, "status=$status")
        }
    }

    /** ラベルは受信のセットアップ手順の「番号. タイトル」で組む。 */
    @Test
    fun labelIsNumberedStepTitle() {
        assertEquals("1. FCM の購読", convert(setupItem(id = ReceiveSetupSteps.FCM_ID, status = SetupStatus.TODO)).label)
        assertEquals("2. 受信テスト", convert(setupItem(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.TODO)).label)
    }

    /** 受信のセットアップの項目は診断では修復手段を持たず、誘導リンクだけを担う。 */
    @Test
    fun hasNoDirectFix() {
        val item = convert(setupItem(status = SetupStatus.TODO))
        assertNull(item.fixLabel)
        assertNull(item.onFix)
        assertNull(item.fixGuidance)
    }

    /** 直接の操作が要る未達（TODO）は、状態の事実に自手順への誘導文を添える。 */
    @Test
    fun todoDetailAppendsGuidance() {
        val fact = "今の受信 topic を購読できていません。"
        val item = convert(setupItem(status = SetupStatus.TODO, statusDetail = fact))
        assertTrue(item.detail!!.contains(fact))
        assertTrue(item.detail.contains(ReceiveSetupSteps.guidanceTo(ReceiveSetupSteps.FCM_ID)))
    }

    /** 事実が無い未達でも、誘導文だけは detail に出す。 */
    @Test
    fun todoWithoutFactStillHasGuidance() {
        val item = convert(setupItem(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.TODO))
        assertEquals(ReceiveSetupSteps.guidanceTo(ReceiveSetupSteps.SELF_TEST_ID), item.detail)
    }

    /** 前提未達（BLOCKED）は事実が既に先行の対処を指すため、自手順の誘導文を重ねない。 */
    @Test
    fun blockedDetailKeepsFactsWithoutOwnGuidance() {
        val fact = "受信に必要な設定が揃っていないため実行できません。先に接続設定と暗号キーを取り込んでください。"
        val item = convert(setupItem(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.BLOCKED, statusDetail = fact))
        assertEquals(fact, item.detail)
    }

    /** 未確認（UNKNOWN）は事実だけを示し、誘導文は添えない。 */
    @Test
    fun unknownDetailKeepsFactsOnly() {
        val fact = "まだ実行していません。"
        val item = convert(setupItem(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.UNKNOWN, statusDetail = fact))
        assertEquals(fact, item.detail)
    }

    /** 合格（DONE）は事実のみで、誘導文も誘導リンクも持たない。 */
    @Test
    fun doneHasFactsAndNoLink() {
        val fact = "サーバ経由の配送を確認しました。"
        val item = convert(setupItem(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.DONE, statusDetail = fact))
        assertEquals(fact, item.detail)
        assertNull(item.link)
    }

    /** 未達の項目は「セットアップを開く」誘導リンクを持ち、押すと onOpenSetup が呼ばれる。 */
    @Test
    fun nonDoneCarriesSetupLink() {
        var opened = false
        val item = convert(setupItem(status = SetupStatus.TODO), onOpenSetup = { opened = true })
        assertEquals("セットアップを開く", item.link!!.label)
        item.link.onOpen()
        assertTrue(opened)
    }

    /** 情報項目（UNKNOWN）にも誘導リンクを出す。 */
    @Test
    fun unknownAlsoCarriesSetupLink() {
        val item = convert(setupItem(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.UNKNOWN))
        assertEquals("セットアップを開く", item.link!!.label)
    }

    /** 手順の列は同じ順序・id で診断項目列へ写る。 */
    @Test
    fun preservesOrderAndIds() {
        val items = ReceiveSetupSteps.orderedIds.map { setupItem(id = it, status = SetupStatus.TODO) }
        val converted = receiveSetupHealthItems(items, {})
        assertEquals(ReceiveSetupSteps.orderedIds, converted.map { it.id })
    }

    /**
     * FCM の購読を依頼している間は情報（ⓘ）にとどまり、不合格の項目に数えないため警告バナーを出さない。
     * 購読を終えるまでの一時的な状態を、対処の要る未達として知らせないため。
     */
    @Test
    fun subscribingIsInfoAndRaisesNoBanner() {
        val items = healthItemsFor(FcmSetupState.SUBSCRIBING)

        assertEquals(HealthCheckState.INFO, items.single { it.id == ReceiveSetupSteps.FCM_ID }.state)
        assertNull(setupBannerTarget(failingHealthCheckIds(items)))
    }

    /** 突き合わせが止まって購読できていなければ不合格（✗）で、警告バナーは受信のセットアップへ導く。 */
    @Test
    fun notSubscribedIsFailingAndBannerTargetsReceiveSetup() {
        val items = healthItemsFor(FcmSetupState.NOT_SUBSCRIBED)

        assertEquals(HealthCheckState.FAILING, items.single { it.id == ReceiveSetupSteps.FCM_ID }.state)
        assertEquals(ShellDestination.ReceiveSetup, setupBannerTarget(failingHealthCheckIds(items)))
    }

    /** Google Play 開発者サービスが無い端末では、FCM の購読と受信テストを情報（ⓘ）にとどめ、警告バナーを出さない。 */
    @Test
    fun noPlayServicesRaisesNoBanner() {
        val items = healthItemsFor(FcmSetupState.NO_PLAY_SERVICES)

        assertTrue(items.all { it.state == HealthCheckState.INFO }, items.toString())
        assertNull(setupBannerTarget(failingHealthCheckIds(items)))
    }
}
