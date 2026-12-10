package to.sava.peranta.ui.setup

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SetupChecklistTest {

    private fun item(
        id: String = FCM,
        title: String = "FCM の購読",
        description: String? = "この端末の受信 topic を購読します。",
        status: SetupStatus = SetupStatus.TODO,
        statusDetail: String? = null,
        action: SetupAction? = null,
    ): SetupItemUi = SetupItemUi(
        id = id,
        title = title,
        description = description,
        status = status,
        statusDetail = statusDetail,
        action = action,
    )

    /** 常設モードは番号付きタイトル・状態バッジ・説明文・主操作ボタンを描く。 */
    @Test
    fun standingModeRendersNumberedTitleBadgeDescriptionAndAction() = runComposeUiTest {
        setContent {
            SetupChecklist(
                items = listOf(item(action = SetupAction(label = "購読をやり直す", run = {}))),
                mode = SetupChecklistMode.STANDING,
            )
        }
        onNodeWithText("1. FCM の購読").assertIsDisplayed()
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}$FCM").assertIsDisplayed()
        onNodeWithText("この端末の受信 topic を購読します。").assertIsDisplayed()
        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}$FCM").assertIsDisplayed()
    }

    /** ページ内モードは番号と説明文を省き、タイトルだけを描く。 */
    @Test
    fun inPageModeOmitsNumberAndDescription() = runComposeUiTest {
        setContent {
            SetupChecklist(
                items = listOf(item()),
                mode = SetupChecklistMode.IN_PAGE,
            )
        }
        onNodeWithText("FCM の購読").assertIsDisplayed()
        onNodeWithText("1. FCM の購読").assertDoesNotExist()
        onNodeWithText("この端末の受信 topic を購読します。").assertDoesNotExist()
    }

    /** 未確認（UNKNOWN）は ─ バッジに「未確認」の文言を添える。 */
    @Test
    fun unknownStatusShowsUnknownLabel() = runComposeUiTest {
        setContent {
            SetupChecklist(
                items = listOf(item(id = SELF_TEST, status = SetupStatus.UNKNOWN)),
                mode = SetupChecklistMode.STANDING,
            )
        }
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}$SELF_TEST").assertIsDisplayed()
        onNodeWithText("未確認").assertIsDisplayed()
    }

    /** 状態バッジは合格 ✓ / 未達 ✗ / 未確認 ─ を描き分ける。 */
    @Test
    fun statusBadgeDistinguishesDoneTodoAndUnknown() = runComposeUiTest {
        setContent {
            SetupChecklist(
                items = listOf(
                    item(id = NLS, status = SetupStatus.DONE),
                    item(id = FCM, status = SetupStatus.TODO),
                    item(id = SELF_TEST, status = SetupStatus.UNKNOWN),
                ),
                mode = SetupChecklistMode.STANDING,
            )
        }
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}$NLS").assertTextEquals("✓")
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}$FCM").assertTextEquals("✗")
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}$SELF_TEST").assertTextEquals("─")
    }

    /** 主操作ボタンを押すと action.run が呼ばれる。 */
    @Test
    fun actionButtonInvokesRun() = runComposeUiTest {
        var ran = false
        setContent {
            SetupChecklist(
                items = listOf(item(action = SetupAction(label = "購読をやり直す", run = { ran = true }))),
                mode = SetupChecklistMode.STANDING,
            )
        }
        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}$FCM").performClick()
        assertTrue(ran)
    }

    private companion object {
        const val FCM = ReceiveSetupSteps.FCM_ID
        const val SELF_TEST = ReceiveSetupSteps.SELF_TEST_ID
        const val NLS = WizardFlow.ITEM_NLS
    }
}
