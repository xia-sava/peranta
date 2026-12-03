package to.sava.peranta.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.receive.FakePollCursorStore
import to.sava.peranta.receive.PollCatchUp
import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollCursor
import to.sava.peranta.receive.PollTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * FCM で起こされたときの待ちと予約（[PollWake]）と、取りに行く前後の判断（[pollReceiveTopicOf]・[pollReceiveGate]・
 * [pollReceiveTopicUnlessClosed]・[pollDeliveryBlocker]・[pollCatchUpNeedsRetry]・[staleTopicAfterCatchUp]）を
 * 検証する（§3.2「FCM 経由」・§11）。待ちは仮想時間で確かめる。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PollWakeTest {

    private val current = "upCurrent0001"
    private val previous = "upPrevious001"
    private val wait = 9.seconds

    private val ready = PerantaConfig(
        host = "peranta.example.com",
        accessToken = "tk_example",
        deviceName = "tablet",
        sharedKeyBase64 = "a2V5",
        keyId = "1",
        unifiedPushEndpoint = "https://peranta.example.com/$current?up=1",
    )

    private val fetched = PollCatchUpResult.Fetched(
        since = "100",
        refetched = false,
        triggerAlreadyDelivered = false,
        triggerMessageMissing = false,
        events = emptyList(),
    )

    /** 取得を [takes] だけかけて [result] で終える [PollWake] と、予約の回数・取得が終わったかを持つ。 */
    private class Harness(scope: CoroutineScope, takes: Duration, result: PollCatchUpResult?, wait: Duration) {
        var scheduled = 0
        var catchUpFinished = false
        val wake = PollWake(
            scope = scope,
            catchUp = {
                delay(takes)
                catchUpFinished = true
                result
            },
            scheduleRetry = { scheduled++ },
            wait = wait,
        )
    }

    /** 取得を走らせるプロセスの寿命のスコープ。仮想時間の上で動かす。 */
    private fun TestScope.processScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

    /** 待つ時間のうちに取得が成功で終われば、終わった時点で戻り、やり直しの仕事は予約しない。 */
    @Test
    fun successWithinWaitSchedulesNothing() = runTest {
        val scope = processScope()
        val harness = Harness(scope,takes = 1.seconds, result = fetched, wait = wait)

        harness.wake.handle(PollTrigger(), delivery = null)

        assertEquals(1.seconds.inWholeMilliseconds, currentTime)
        assertEquals(0, harness.scheduled)
        scope.cancel()
    }

    /** 待つ時間のうちに取得がやり直しの対象の結果で終われば、やり直しの仕事を 1 回だけ予約する。 */
    @Test
    fun failureWithinWaitSchedulesOnce() = runTest {
        listOf(PollCatchUpResult.FetchFailed, PollCatchUpResult.CursorUnavailable, null).forEach { result ->
            val scope = processScope()
            val harness = Harness(scope,takes = 1.seconds, result = result, wait = wait)

            harness.wake.handle(PollTrigger(), delivery = null)
            advanceUntilIdle()

            assertEquals(1, harness.scheduled, "result=$result")
            scope.cancel()
        }
    }

    /** 待つ時間を過ぎても終わらなければ、待ちを打ち切ってやり直しの仕事を予約し、取得は取り消さずに最後まで続ける。 */
    @Test
    fun timeoutSchedulesWithoutCancellingCatchUp() = runTest {
        val scope = processScope()
        val harness = Harness(scope,takes = 20.seconds, result = fetched, wait = wait)

        harness.wake.handle(PollTrigger(), delivery = null)

        assertEquals(wait.inWholeMilliseconds, currentTime)
        assertEquals(1, harness.scheduled)
        assertFalse(harness.catchUpFinished)

        advanceUntilIdle()

        assertTrue(harness.catchUpFinished)
        assertEquals(1, harness.scheduled)
        scope.cancel()
    }

    /** 待つ時間を過ぎた取得があとで失敗で終われば、終わった時点でもう一度予約する（一意の名前で重ならない）。 */
    @Test
    fun timeoutThenFailureSchedulesAgainWhenFinished() = runTest {
        val scope = processScope()
        val harness = Harness(scope,takes = 20.seconds, result = PollCatchUpResult.FetchFailed, wait = wait)

        harness.wake.handle(PollTrigger(), delivery = null)
        advanceUntilIdle()

        assertEquals(2, harness.scheduled)
        scope.cancel()
    }

    /** 取りに行ける設定が揃っていれば、UnifiedPush のエンドポイントの topic（クエリを落としたもの）を返す。 */
    @Test
    fun pollReceiveTopicIsEndpointTopic() {
        assertEquals(current, pollReceiveTopicOf(ready))
    }

    /** 取りに行く先・復号・受信 topic のどれかが欠けていれば、取りに行く受信 topic は無い。 */
    @Test
    fun pollReceiveTopicRequiresEverySetting() {
        listOf(
            "host" to ready.copy(host = ""),
            "accessToken" to ready.copy(accessToken = null),
            "blank accessToken" to ready.copy(accessToken = " "),
            "deviceName" to ready.copy(deviceName = null),
            "sharedKey" to ready.copy(sharedKeyBase64 = null),
            "keyId" to ready.copy(keyId = null),
            "endpoint" to ready.copy(unifiedPushEndpoint = null),
            "blank endpoint" to ready.copy(unifiedPushEndpoint = ""),
        ).forEach { (missing, config) -> assertNull(pollReceiveTopicOf(config), "missing=$missing") }
    }

    /** 受信を閉じたあとは、設定が揃っていても取りに行かない。閉じていなければ設定で決まる。 */
    @Test
    fun gateClosesAfterReceiveIsClosed() {
        assertEquals(PollReceiveGate.Closed, pollReceiveGate(closed = true, config = ready))
        assertEquals(PollReceiveGate.Closed, pollReceiveGate(closed = true, config = PerantaConfig()))
        assertEquals(PollReceiveGate.Open(current), pollReceiveGate(closed = false, config = ready))
        assertEquals(PollReceiveGate.NotConfigured, pollReceiveGate(closed = false, config = PerantaConfig()))
    }

    /** 受信を閉じたあとは、取りに行く受信 topic が無い。閉じていなければ設定から導いた topic になる。 */
    @Test
    fun receiveTopicIsAbsentAfterClose() {
        assertNull(pollReceiveTopicUnlessClosed(closed = true, config = ready))
        assertEquals(current, pollReceiveTopicUnlessClosed(closed = false, config = ready))
    }

    /** 受信を閉じたあとは、カーソルを置こうとしても置かずに null を返す（消したカーソルを書き戻さない）。 */
    @Test
    fun initializeCursorDoesNothingAfterClose() = runTest {
        val store = FakePollCursorStore()
        val catchUp = PollCatchUp(
            fetchHistory = { _, _ -> emptyList() },
            cursorStore = store,
            receiveTopic = { pollReceiveTopicUnlessClosed(closed = true, config = ready) },
            handleEvent = { error("no event is expected") },
        )

        assertNull(catchUp.initializeCursor())
        assertTrue(store.saved.isEmpty())
    }

    /**
     * 取りに行ったメッセージは、受信を閉じたあと（設定に依らず）と、復号・表示に要る設定が無いときは受信処理へ
     * 渡せない（呼び出し側が例外にし、渡し終えた扱いにしない）。どちらも無ければ渡せる。
     */
    @Test
    fun deliveryIsBlockedAfterCloseOrWithoutReceiveSettings() {
        listOf(
            Triple("closed", true, ready),
            Triple("closed and unconfigured", true, PerantaConfig()),
            Triple("unconfigured", false, ready.copy(sharedKeyBase64 = null)),
        ).forEach { (case, closed, config) ->
            assertNotNull(pollDeliveryBlocker(closed, config), case)
        }
        assertNull(pollDeliveryBlocker(closed = false, config = ready))
    }

    /** 取得の失敗・カーソルを読めなかったとき・想定外の例外で終わったとき（null）は、やり直しの仕事の対象にする。 */
    @Test
    fun retriesFailedCatchUp() {
        listOf(null, PollCatchUpResult.FetchFailed, PollCatchUpResult.CursorUnavailable).forEach { result ->
            assertTrue(pollCatchUpNeedsRetry(result), "result=$result")
        }
    }

    /** 取りに行けた・取りに行く必要が無かったときは、やり直さない。 */
    @Test
    fun doesNotRetryFinishedCatchUp() {
        listOf(
            PollCatchUpResult.NotConfigured,
            PollCatchUpResult.StaleTopic(previous),
            PollCatchUpResult.CursorInitialized(PollCursor.FromTime(current, 100), saved = true),
            fetched,
        ).forEach { result -> assertFalse(pollCatchUpNeedsRetry(result), "result=$result") }
    }

    /** topic の違うきっかけではその topic を、設定の無い端末を topic 付きのきっかけが起こしたときはその topic を解除する。 */
    @Test
    fun releasesTriggerTopicOfStaleOrUnconfiguredWake() {
        val trigger = PollTrigger(topic = previous)

        assertEquals(previous, staleTopicAfterCatchUp(PollCatchUpResult.StaleTopic(previous), trigger, closed = false))
        assertEquals(previous, staleTopicAfterCatchUp(PollCatchUpResult.NotConfigured, trigger, closed = false))
    }

    /** 受信を閉じたあと・topic の無いきっかけ・取りに行けた結果では、何も解除しない。 */
    @Test
    fun releasesNothingOtherwise() {
        listOf(
            Triple(PollCatchUpResult.NotConfigured, PollTrigger(topic = previous), true),
            Triple(PollCatchUpResult.StaleTopic(previous), PollTrigger(topic = previous), true),
            Triple(PollCatchUpResult.NotConfigured, PollTrigger(), false),
            Triple(fetched, PollTrigger(topic = current), false),
            Triple(null, PollTrigger(topic = current), false),
        ).forEach { (result, trigger, closed) ->
            assertNull(staleTopicAfterCatchUp(result, trigger, closed), "result=$result trigger=$trigger closed=$closed")
        }
    }
}
