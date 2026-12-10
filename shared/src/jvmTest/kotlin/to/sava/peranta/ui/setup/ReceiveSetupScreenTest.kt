package to.sava.peranta.ui.setup

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import to.sava.peranta.net.SelfTestStatus
import to.sava.peranta.ui.FixAid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReceiveSetupScreenTest {

    /** 呼び出しごとに順番に結果を返す供給元（再チェックで状態が変わる様子を模す）。 */
    private class QueueProvider(private val results: List<List<SetupItemUi>>) : SetupItemsProvider {
        var calls = 0
        override suspend fun items(): List<SetupItemUi> {
            val index = minOf(calls, results.size - 1)
            calls++
            return results[index]
        }
    }

    private fun provider(vararg items: SetupItemUi): QueueProvider =
        QueueProvider(listOf(items.toList()))

    private fun item(
        id: String,
        status: SetupStatus = SetupStatus.DONE,
        aids: List<FixAid> = emptyList(),
        action: SetupAction? = null,
    ): SetupItemUi = SetupItemUi(
        id = id,
        title = ReceiveSetupSteps.titleOf(id),
        description = ReceiveSetupSteps.descriptionOf(id),
        status = status,
        statusDetail = null,
        aids = aids,
        action = action,
    )

    /**
     * この画面の存在理由の回帰テスト。全項目がオールグリーン（DONE）でも、
     * コピーチップと主操作ボタンが同じ位置に出続ける。
     */
    @Test
    fun standingToolsRemainWhenAllDone() = runComposeUiTest {
        setContent {
            ReceiveSetupScreen(
                provider = provider(
                    item(
                        id = ReceiveSetupSteps.FCM_ID,
                        action = SetupAction(label = "購読をやり直す", run = {}),
                    ),
                    item(
                        id = ReceiveSetupSteps.SELF_TEST_ID,
                        action = SetupAction(label = "再実行", run = {}),
                    ),
                ),
                onCopyText = { _, _ -> },
            )
        }
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertTextEquals("✓")
        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertIsDisplayed()
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").assertTextEquals("✓")
        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").assertIsDisplayed()
    }

    /** 「今すぐ再チェック」で供給元を再度呼び、新しい結果を反映する。 */
    @Test
    fun recheckReloadsProvider() = runComposeUiTest {
        val provider = QueueProvider(
            listOf(
                listOf(item(id = ReceiveSetupSteps.FCM_ID, status = SetupStatus.TODO)),
                listOf(item(id = ReceiveSetupSteps.FCM_ID, status = SetupStatus.DONE)),
            ),
        )
        setContent { ReceiveSetupScreen(provider = provider) }

        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertTextEquals("✗")
        onNodeWithTag(TAG_RECEIVE_SETUP_RECHECK).performClick()
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertTextEquals("✓")
        assertEquals(2, provider.calls)
    }

    /** 手順の操作（購読をやり直す）を実行すると、その操作のあとに自動再チェックが走り、新しい結果を反映する。 */
    @Test
    fun actionRunTriggersRecheck() = runComposeUiTest {
        var actionRan = false
        val provider = QueueProvider(
            listOf(
                listOf(
                    item(
                        id = ReceiveSetupSteps.FCM_ID,
                        status = SetupStatus.TODO,
                        action = SetupAction(label = "購読をやり直す", run = { actionRan = true }),
                    ),
                ),
                listOf(item(id = ReceiveSetupSteps.FCM_ID, status = SetupStatus.DONE)),
            ),
        )
        setContent { ReceiveSetupScreen(provider = provider) }

        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.FCM_ID}").performClick()
        assertTrue(actionRan)
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertTextEquals("✓")
        assertTrue(provider.calls >= 2)
    }

    /** コピーチップ（FixAid.Copy）押下では再チェックが走らず、操作（FixAid.Action）押下でのみ走る。 */
    @Test
    fun copyChipDoesNotRecheckButActionChipDoes() = runComposeUiTest {
        val provider = provider(
            item(
                id = ReceiveSetupSteps.FCM_ID,
                aids = listOf(
                    FixAid.Copy(label = "サーバーURL", value = "https://example.com"),
                    FixAid.Action(label = "設定を開く", onRun = {}),
                ),
            ),
        )
        setContent { ReceiveSetupScreen(provider = provider, onCopyText = { _, _ -> }) }

        onNodeWithTag("${TAG_SETUP_AID_PREFIX}${ReceiveSetupSteps.FCM_ID}-0").performClick()
        waitForIdle()
        assertEquals(1, provider.calls)
        onNodeWithTag("${TAG_SETUP_AID_PREFIX}${ReceiveSetupSteps.FCM_ID}-1").performClick()
        waitForIdle()
        assertTrue(provider.calls >= 2)
    }

    /** externalRefreshKey が変わると再読込する（Android の ON_RESUME 再チェック相当）。 */
    @Test
    fun externalRefreshKeyReloadsProvider() = runComposeUiTest {
        val provider = QueueProvider(
            listOf(
                listOf(item(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.TODO)),
                listOf(item(id = ReceiveSetupSteps.SELF_TEST_ID, status = SetupStatus.DONE)),
            ),
        )
        val key = mutableStateOf(0)
        setContent { ReceiveSetupScreen(provider = provider, externalRefreshKey = key.value) }

        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").assertTextEquals("✗")
        runOnIdle { key.value = 1 }
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").assertTextEquals("✓")
        assertEquals(2, provider.calls)
    }

    /** 自動再チェックの間隔を [rounds] 回ぶん、時計を進める。 */
    private fun ComposeUiTest.advanceFollowUpRounds(rounds: Int) {
        repeat(rounds) { mainClock.advanceTimeBy(FOLLOW_UP_RECHECK_INTERVAL_MILLIS) }
        waitForIdle()
    }

    private fun selfTest(status: SetupStatus, inProgress: Boolean): SetupItemUi =
        item(
            id = ReceiveSetupSteps.SELF_TEST_ID,
            status = status,
            action = SetupAction(label = "テスト実行", run = {}),
        ).copy(inProgress = inProgress)

    /**
     * 操作のあと、動いている手順（実行中の受信テスト）がある間は、操作の直後の 3 回を越えて自動再チェックを続け、
     * 届かなかった結末まで反映する。動かなくなったら止める。
     */
    @Test
    fun followUpContinuesWhileItemIsInProgress() = runComposeUiTest {
        val provider = QueueProvider(
            listOf(listOf(selfTest(SetupStatus.UNKNOWN, inProgress = false))) +
                List(RUNNING_LOADS) { listOf(selfTest(SetupStatus.UNKNOWN, inProgress = true)) } +
                listOf(listOf(selfTest(SetupStatus.TODO, inProgress = false))),
        )
        setContent { ReceiveSetupScreen(provider = provider) }

        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").performClick()
        advanceFollowUpRounds(FOLLOW_UP_RECHECK_MAX_COUNT + 2)

        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").assertTextEquals("✗")
        // 開いたとき 1 回、操作の直後 1 回、自動再チェックで実行中を 5 回と結末を 1 回読んで止まる。
        assertEquals(1 + RUNNING_LOADS + 1, provider.calls)
    }

    /** 動いている手順が終わらなくても、自動再チェックは上限（10 回）で打ち切る。 */
    @Test
    fun followUpStopsAtLimitWhileItemKeepsMoving() = runComposeUiTest {
        val provider = QueueProvider(
            listOf(
                listOf(selfTest(SetupStatus.UNKNOWN, inProgress = false)),
                listOf(selfTest(SetupStatus.UNKNOWN, inProgress = true)),
            ),
        )
        setContent { ReceiveSetupScreen(provider = provider) }

        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").performClick()
        advanceFollowUpRounds(FOLLOW_UP_RECHECK_MAX_COUNT * 2)

        // 開いたとき 1 回、操作の直後 1 回、自動再チェック 10 回。
        assertEquals(1 + 1 + FOLLOW_UP_RECHECK_MAX_COUNT, provider.calls)
    }

    /** 操作しなくても、画面を開いたときに動いている手順（依頼中の購読）があれば、終わるまで自動再チェックで追う。 */
    @Test
    fun followUpStartsWhenOpenedWithItemInProgress() = runComposeUiTest {
        val subscribing = item(id = ReceiveSetupSteps.FCM_ID, status = SetupStatus.UNKNOWN).copy(inProgress = true)
        val subscribed = item(id = ReceiveSetupSteps.FCM_ID, status = SetupStatus.DONE)
        val provider = QueueProvider(listOf(listOf(subscribing), listOf(subscribing), listOf(subscribed)))
        setContent { ReceiveSetupScreen(provider = provider) }

        advanceFollowUpRounds(FOLLOW_UP_RECHECK_MAX_COUNT)

        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertTextEquals("✓")
        assertEquals(3, provider.calls)
    }

    /** FCM の購読を依頼している間は、✗ ではなく未確認（─ と「未確認」）で出し、購読をやり直すボタンは残す。 */
    @Test
    fun subscribingFcmShowsUnknownBadgeAndKeepsResubscribe() = runComposeUiTest {
        val provider = provider(
            *receiveSetupItems(
                fcmState = FcmSetupState.SUBSCRIBING,
                selfTestStatus = SelfTestStatus.NotRun,
                onResubscribe = {},
                onRunSelfTest = {},
            ).toTypedArray(),
        )
        setContent { ReceiveSetupScreen(provider = provider) }

        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertTextEquals("─")
        onNodeWithText("購読を依頼しています。数秒お待ちください（自動で再チェックされます）。").assertIsDisplayed()
        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertIsDisplayed()
    }

    private companion object {
        /** 操作のあと実行中を返し続ける読み込みの回数。操作の直後に必ず行う 3 回の自動再チェックを越える。 */
        const val RUNNING_LOADS = 6
    }
}
