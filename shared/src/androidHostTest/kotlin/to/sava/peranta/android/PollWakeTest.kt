package to.sava.peranta.android

import com.google.firebase.messaging.RemoteMessage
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
import to.sava.peranta.receive.FcmPriority
import to.sava.peranta.receive.FcmWakeRecord
import to.sava.peranta.receive.PollCatchUp
import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollCursor
import to.sava.peranta.receive.PollTrigger
import to.sava.peranta.receive.WakeResult
import to.sava.peranta.receive.WakeSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * FCM で起こされたときの待ちと予約と、取得が終わったときのきっかけと結果の受け渡しと、起こされた 1 回の受信経路の計測の
 * 記録（[PollWake]・[wakeRecordOf]・[periodicWakeRecordOf]）と、計測を記録するかの判断（[deliveryRecordingEnabled]）と、
 * 取りに行く前後の判断
 * （[pollReceiveTopicOf]・[pollReceiveGate]・[pollReceiveTopicUnlessClosed]・[pollDeliveryBlocker]・
 * [pollCatchUpNeedsRetry]・[staleTopicAfterCatchUp]）と、定期取得の仕事の登録・取り消しの判断
 * （[periodicCatchUpActionOf]）を検証する（§3.2「FCM 経由」・§11）。
 * 待ちは仮想時間で確かめる。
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

    /** high で送られて normal で届いた FCM の配送の情報。 */
    private val fcmDelivery = FcmDelivery(
        priority = RemoteMessage.PRIORITY_NORMAL,
        originalPriority = RemoteMessage.PRIORITY_HIGH,
        sentAtEpochMillis = 1_764_000_000_500L,
        receivedAtEpochMillis = 1_764_000_002_000L,
    )

    /**
     * 取得を [takes] だけかけて [result] で終える [PollWake] と、予約の回数・取得が終わったか・記録・取得が終わったときに
     * 渡されたきっかけと結果を持つ。
     */
    private class Harness(
        scope: CoroutineScope,
        takes: Duration,
        result: PollCatchUpResult?,
        wait: Duration,
        now: () -> Long = { 0L },
    ) {
        var scheduled = 0
        var catchUpFinished = false
        val recorded = mutableListOf<FcmWakeRecord>()
        val finished = mutableListOf<Pair<PollTrigger, PollCatchUpResult?>>()
        val wake = PollWake(
            scope = scope,
            catchUp = {
                delay(takes)
                catchUpFinished = true
                result
            },
            scheduleRetry = { scheduled++ },
            recordWake = { recorded += it },
            onCatchUpFinished = { trigger, finishedResult -> finished += trigger to finishedResult },
            wait = wait,
            now = now,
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

    /** 待つ時間のうちに終わった取得は、終わった時点で 1 回だけ、結果とともに記録する。 */
    @Test
    fun recordsWakeWhenCatchUpFinishesWithinWait() = runTest {
        val scope = processScope()
        val harness = Harness(scope, takes = 1.seconds, result = fetched, wait = wait)

        harness.wake.handle(PollTrigger(), delivery = fcmDelivery)

        assertEquals(1, harness.recorded.size)
        assertEquals(WakeResult.FETCHED, harness.recorded.single().result)
        scope.cancel()
    }

    /** 待つ時間を過ぎた取得も、待ちを打ち切った時点ではなく、取得が終わった時点で結果とともに記録する。 */
    @Test
    fun recordsWakeAfterWaitTimesOut() = runTest {
        val scope = processScope()
        val harness = Harness(scope, takes = 20.seconds, result = PollCatchUpResult.FetchFailed, wait = wait)

        harness.wake.handle(PollTrigger(), delivery = fcmDelivery)
        assertTrue(harness.recorded.isEmpty())

        advanceUntilIdle()

        assertEquals(listOf(WakeResult.FETCH_FAILED), harness.recorded.map { it.result })
        scope.cancel()
    }

    /**
     * FCM に起こされた 1 回は、FCM の受け口が受け取った時刻・届いたときと送られたときの優先度・FCM が受け付けた時刻・
     * 元メッセージの時刻を残し、FCM に起こされたものとして記録する。
     */
    @Test
    fun recordsFcmDeliveryOfWake() = runTest {
        val scope = processScope()
        val harness = Harness(scope, takes = 1.seconds, result = fetched, wait = wait, now = { 999_999L })

        harness.wake.handle(PollTrigger(messageEpochSeconds = 1_764_000_000L), delivery = fcmDelivery)

        val record = harness.recorded.single()
        assertEquals(WakeSource.FCM, record.source)
        assertEquals(fcmDelivery.receivedAtEpochMillis, record.receivedAtEpochMillis)
        assertEquals(FcmPriority.NORMAL, record.priority)
        assertEquals(FcmPriority.HIGH, record.originalPriority)
        assertEquals(fcmDelivery.sentAtEpochMillis, record.fcmSentAtEpochMillis)
        assertEquals(1_764_000_000L, record.messageEpochSeconds)
        scope.cancel()
    }

    /** FCM の配送の情報が無い（debug ビルド限定の受け口から起こした）1 回は、その旨と起こされた時刻で記録し、優先度を持たない。 */
    @Test
    fun recordsDebugPollWakeWithoutPriorities() = runTest {
        val scope = processScope()
        val harness = Harness(scope, takes = 1.seconds, result = fetched, wait = wait, now = { 123_456L })

        harness.wake.handle(PollTrigger(), delivery = null)

        val record = harness.recorded.single()
        assertEquals(WakeSource.DEBUG_POLL, record.source)
        assertEquals(123_456L, record.receivedAtEpochMillis)
        assertNull(record.priority)
        assertNull(record.originalPriority)
        assertNull(record.fcmSentAtEpochMillis)
        scope.cancel()
    }

    /**
     * 定期取得の 1 回は、定期取得として、始めた時刻を起こされた時刻にして記録する。FCM の配送の情報も元メッセージの
     * 時刻も無いため、優先度・FCM が受け付けた時刻・元メッセージの時刻を持たない。
     */
    @Test
    fun periodicWakeRecordHasNoDeliveryInformation() {
        val record = periodicWakeRecordOf(startedAtEpochMillis = 123_456L, result = fetched)

        assertEquals(
            FcmWakeRecord(
                receivedAtEpochMillis = 123_456L,
                source = WakeSource.PERIODIC,
                result = WakeResult.FETCHED,
            ),
            record,
        )
    }

    /** 定期取得が取りに行けなかった 1 回も、その結果の種別で記録する。想定外の例外（null）は失敗とする。 */
    @Test
    fun periodicWakeRecordKeepsFailedResult() {
        listOf(
            PollCatchUpResult.FetchFailed to WakeResult.FETCH_FAILED,
            PollCatchUpResult.CursorUnavailable to WakeResult.CURSOR_UNAVAILABLE,
            null to WakeResult.FAILED,
        ).forEach { (result, kind) ->
            val record = periodicWakeRecordOf(startedAtEpochMillis = 1L, result = result)

            assertEquals(WakeSource.PERIODIC, record.source, "result=$result")
            assertEquals(kind, record.result, "result=$result")
        }
    }

    /**
     * 定期取得の仕事は、取りに行けるなら登録し、取りに行ける設定が無ければ取り消し、受信を閉じたあと（消去が
     * 取り消す）は登録も取り消しもしない。
     */
    @Test
    fun periodicCatchUpActionFollowsGate() {
        listOf(
            PollReceiveGate.Open(current) to PeriodicCatchUpAction.SCHEDULE,
            PollReceiveGate.NotConfigured to PeriodicCatchUpAction.CANCEL,
            PollReceiveGate.Closed to PeriodicCatchUpAction.NONE,
        ).forEach { (gate, action) -> assertEquals(action, periodicCatchUpActionOf(gate), "gate=$gate") }
    }

    /** 待つ時間のうちに終わった取得は、終わった時点で 1 回だけ、きっかけと結果を渡す（受信テストの判定に使う）。 */
    @Test
    fun reportsTriggerAndResultWhenCatchUpFinishes() = runTest {
        val scope = processScope()
        val harness = Harness(scope, takes = 1.seconds, result = fetched, wait = wait)
        val trigger = PollTrigger(topic = current, messageEpochSeconds = 100L, messageId = "MarkerMsg001")

        harness.wake.handle(trigger, delivery = fcmDelivery)

        assertEquals(listOf<Pair<PollTrigger, PollCatchUpResult?>>(trigger to fetched), harness.finished)
        scope.cancel()
    }

    /**
     * 待つ時間を過ぎた取得も、待ちを打ち切った時点ではなく、取得が終わった時点で渡す。想定外の例外で終わった
     * 取得（null）も、その結果のまま渡す。
     */
    @Test
    fun reportsTriggerAndResultAfterWaitTimesOut() = runTest {
        val scope = processScope()
        val harness = Harness(scope, takes = 20.seconds, result = null, wait = wait)
        val trigger = PollTrigger(messageId = "MarkerMsg001")

        harness.wake.handle(trigger, delivery = null)
        assertTrue(harness.finished.isEmpty())

        advanceUntilIdle()

        assertEquals(listOf<Pair<PollTrigger, PollCatchUpResult?>>(trigger to null), harness.finished)
        scope.cancel()
    }

    /** 取得が想定外の例外で終わった（null）1 回も、失敗として記録する。 */
    @Test
    fun recordsUnexpectedFailureOfWake() = runTest {
        val scope = processScope()
        val harness = Harness(scope, takes = 1.seconds, result = null, wait = wait)

        harness.wake.handle(PollTrigger(), delivery = fcmDelivery)
        advanceUntilIdle()

        assertEquals(listOf(WakeResult.FAILED), harness.recorded.map { it.result })
        scope.cancel()
    }

    /**
     * 受信経路の計測は、取りに行ける設定がある端末でだけ記録する（UnifiedPush の経路の受信処理も同じ）。受信を閉じたあとは
     * 設定に依らず記録しない。
     */
    @Test
    fun deliveryRecordingRequiresPollSettingsAndOpenReceive() {
        listOf(
            Triple("open and ready", false, ready) to true,
            Triple("closed", true, ready) to false,
            Triple("no access token", false, ready.copy(accessToken = null)) to false,
            Triple("no endpoint", false, ready.copy(unifiedPushEndpoint = null)) to false,
            Triple("unconfigured", false, PerantaConfig()) to false,
        ).forEach { (case, expected) ->
            val (name, closed, config) = case
            assertEquals(expected, deliveryRecordingEnabled(closed, config), name)
        }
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
