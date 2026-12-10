package to.sava.peranta.android

import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollCursor
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 受信テストの合格の判定（[selfTestPassedByWake]、§10.5）を検証する。待機中のマーカーのメッセージ id を、FCM に
 * 起こされたきっかけの `poll_id` が指し、その回の取得が成功で終わったときだけ合格とする。
 */
class PerantaSelfTestTest {

    private val awaited = "MarkerMsg001"

    private val fetched = PollCatchUpResult.Fetched(
        since = "100",
        refetched = true,
        triggerAlreadyDelivered = false,
        triggerMessageMissing = true,
        events = emptyList(),
    )

    /** 待機中のマーカーの id をきっかけが指し、取得が取りに行けた結果で終われば合格とする。 */
    @Test
    fun matchingIdWithSuccessfulCatchUpPasses() {
        listOf(
            fetched,
            PollCatchUpResult.StaleTopic("upPrevious001"),
            PollCatchUpResult.CursorInitialized(PollCursor.FromTime("upCurrent0001", 100), saved = true),
        ).forEach { result ->
            assertTrue(selfTestPassedByWake(awaited, awaited, result), "result=$result")
        }
    }

    /**
     * 待機中のマーカーの id をきっかけが指しても、取得の失敗・カーソルを読めない・想定外の例外（null）・取りに行ける
     * 設定が無い（受信を閉じたときを含む）で終われば合格にしない。
     */
    @Test
    fun matchingIdWithFailedCatchUpDoesNotPass() {
        listOf(
            PollCatchUpResult.FetchFailed,
            PollCatchUpResult.CursorUnavailable,
            null,
            PollCatchUpResult.NotConfigured,
        ).forEach { result ->
            assertFalse(selfTestPassedByWake(awaited, awaited, result), "result=$result")
        }
    }

    /** きっかけが待機中のマーカーの id と違う id を指していれば、取得が成功しても合格にしない。 */
    @Test
    fun otherIdDoesNotPass() {
        assertFalse(selfTestPassedByWake(awaited, "OtherMsg0001", fetched))
    }

    /** 待機中のマーカーが無い（id が null）ときは、きっかけが id を持っていても合格にしない。 */
    @Test
    fun notAwaitingDoesNotPass() {
        assertFalse(selfTestPassedByWake(null, awaited, fetched))
        assertFalse(selfTestPassedByWake(null, null, fetched))
    }

    /** きっかけに元メッセージの id が無い（やり直しの仕事・定期取得と同じ形）ときは、合格にしない。 */
    @Test
    fun triggerWithoutIdDoesNotPass() {
        assertFalse(selfTestPassedByWake(awaited, null, fetched))
    }
}
