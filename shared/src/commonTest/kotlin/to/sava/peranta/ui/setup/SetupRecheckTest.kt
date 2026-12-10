package to.sava.peranta.ui.setup

import to.sava.peranta.net.FCM_SELF_TEST_TIMEOUT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 反映を追いかける自動再チェックを続けるかの判断（[continuesFollowUpRecheck]）を検証する。 */
class SetupRecheckTest {

    private fun item(inProgress: Boolean): SetupItemUi =
        SetupItemUi(
            id = ReceiveSetupSteps.SELF_TEST_ID,
            title = "受信テスト",
            description = null,
            status = SetupStatus.UNKNOWN,
            statusDetail = null,
            inProgress = inProgress,
        )

    private val moving = listOf(item(inProgress = false), item(inProgress = true))
    private val settled = listOf(item(inProgress = false), item(inProgress = false))

    /**
     * 終えた回数・最低回数・項目の組み合わせごとに続けるかを決める。最低回数までは項目に依らず続け、そのあとは動いている
     * 項目がある間だけ上限（10 回）まで続ける。項目をまだ読めていない（null）ときは動いている項目が無いものとする。
     */
    @Test
    fun continuesWhileBelowMinimumOrMovingWithinLimit() {
        data class Case(val done: Int, val minimum: Int, val items: List<SetupItemUi>?, val expected: Boolean)
        listOf(
            Case(done = 0, minimum = FOLLOW_UP_RECHECK_MIN_COUNT, items = settled, expected = true),
            Case(done = 2, minimum = FOLLOW_UP_RECHECK_MIN_COUNT, items = null, expected = true),
            Case(done = 3, minimum = FOLLOW_UP_RECHECK_MIN_COUNT, items = settled, expected = false),
            Case(done = 3, minimum = FOLLOW_UP_RECHECK_MIN_COUNT, items = moving, expected = true),
            Case(done = 9, minimum = FOLLOW_UP_RECHECK_MIN_COUNT, items = moving, expected = true),
            Case(done = 10, minimum = FOLLOW_UP_RECHECK_MIN_COUNT, items = moving, expected = false),
            Case(done = 0, minimum = 0, items = settled, expected = false),
            Case(done = 0, minimum = 0, items = null, expected = false),
            Case(done = 0, minimum = 0, items = moving, expected = true),
            Case(done = 10, minimum = 0, items = moving, expected = false),
        ).forEach { case ->
            assertEquals(
                case.expected,
                continuesFollowUpRecheck(FollowUpRecheck(done = case.done, minimum = case.minimum), case.items),
                case.toString(),
            )
        }
    }

    /** 上限まで続けた長さは、Android の受信テストの待ち時間を越え、届かなかった結末まで追える。 */
    @Test
    fun limitOutlastsAndroidSelfTestTimeout() {
        assertTrue(
            FOLLOW_UP_RECHECK_INTERVAL_MILLIS * FOLLOW_UP_RECHECK_MAX_COUNT >
                FCM_SELF_TEST_TIMEOUT.inWholeMilliseconds + FOLLOW_UP_RECHECK_INTERVAL_MILLIS,
        )
    }
}
