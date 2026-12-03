package to.sava.peranta.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * FCM の購読を設定と突き合わせる判断（[fcmSubscriptionChange]）と、それに沿って FCM の操作と記録を動かす
 * [FcmSubscriptionSync] の状態の移り方を検証する（§3.2「FCM 経由」・§11）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FcmSubscriptionTest {

    private val current = "upCurrent0001"
    private val previous = "upPrevious001"

    /** FCM の操作を呼んだ順に記録し、操作ごとに決めた結果を返す偽物。 */
    private class FakeFcmOperations : FcmOperations {
        var available = true

        /** false のとき、自動の初期化の切り替えに失敗したことを返す。 */
        var autoInitSucceeds = true

        /** 置くと、購読はこれが完了するまで止まる。 */
        var subscribeGate: CompletableDeferred<FcmTaskResult>? = null

        val calls = mutableListOf<String>()
        val results = mutableMapOf<String, FcmTaskResult>()

        /** 時間内に終わらなかった購読の、あとの失敗の知らせ先。topic ごとに持つ。 */
        val lateFailures = mutableMapOf<String, suspend () -> Unit>()

        override fun isAvailable(): Boolean = available

        override fun setAutoInit(enabled: Boolean): Boolean {
            calls += "autoInit:$enabled"
            return autoInitSucceeds
        }

        override suspend fun subscribe(
            topic: String,
            timeout: Duration,
            onLateFailure: suspend () -> Unit,
        ): FcmTaskResult {
            val result = subscribeGate?.await() ?: run("subscribe:$topic")
            if (result == FcmTaskResult.PENDING) lateFailures[topic] = onLateFailure
            return result
        }

        override suspend fun unsubscribe(topic: String, timeout: Duration): FcmTaskResult = run("unsubscribe:$topic")

        override suspend fun deleteToken(timeout: Duration): FcmTaskResult = run("deleteToken")

        override suspend fun deleteInstallation(timeout: Duration): FcmTaskResult = run("deleteInstallation")

        private fun run(operation: String): FcmTaskResult {
            calls += operation
            return results[operation] ?: FcmTaskResult.COMPLETED
        }
    }

    /** 購読済みの topic を覚えておく偽物。[failLoad]・[failSave] のときは読み書きで I/O の失敗を投げる。 */
    private class FakeFcmSubscriptionRecord(var topic: String?) : FcmSubscriptionRecord {
        var failLoad = false
        var failSave = false

        override suspend fun load(): String? {
            if (failLoad) throw IOException("load failed")
            return topic
        }

        override suspend fun save(topic: String) {
            if (failSave) throw IOException("save failed")
            this.topic = topic
        }

        override suspend fun clear() {
            topic = null
        }
    }

    /** 突き合わせの部品一式。[desired] はあるべき topic、[subscribed] は購読済みの記録。 */
    private class Harness(var desired: String?, subscribed: String?) {
        var closed = false
        var cursorInitialized = 0
        var cursorCleared = 0
        val operations = FakeFcmOperations()
        val record = FakeFcmSubscriptionRecord(subscribed)
        val sync = FcmSubscriptionSync(
            operations = operations,
            record = record,
            desiredTopic = { desired },
            isClosed = { closed },
            initializeCursor = { cursorInitialized++ },
            clearCursor = { cursorCleared++ },
        )
    }

    /** あるべき topic が無く、何も購読していなければ、何も変えない。 */
    @Test
    fun changeKeepsNothingWhenNeitherDesiredNorSubscribed() {
        assertEquals(FcmSubscriptionChange.Keep(null), fcmSubscriptionChange(null, null))
    }

    /** あるべき topic が無いのに購読していれば、その購読を解除する（受信の設定をやめた・エンドポイントを失った）。 */
    @Test
    fun changeUnsubscribesWhenNoLongerDesired() {
        assertEquals(FcmSubscriptionChange.Unsubscribe(previous), fcmSubscriptionChange(null, previous))
    }

    /** 購読済みの topic があるべき topic と同じなら、購読し直さない。 */
    @Test
    fun changeKeepsMatchingSubscription() {
        assertEquals(FcmSubscriptionChange.Keep(current), fcmSubscriptionChange(current, current))
    }

    /** 何も購読していないか、違う topic を購読していれば、あるべき topic を購読する（違う topic は先に解除する）。 */
    @Test
    fun changeSubscribesDesiredTopic() {
        assertEquals(FcmSubscriptionChange.Subscribe(current, replacing = null), fcmSubscriptionChange(current, null))
        assertEquals(FcmSubscriptionChange.Subscribe(current, replacing = previous), fcmSubscriptionChange(current, previous))
    }

    /** 購読していなければ、自動の初期化を有効にして購読し、記録してからカーソルを置く。 */
    @Test
    fun subscribesAndRecordsDesiredTopic() = runTest {
        val harness = Harness(desired = current, subscribed = null)

        harness.sync.reconcile()

        assertEquals(listOf("autoInit:true", "subscribe:$current"), harness.operations.calls)
        assertEquals(current, harness.record.topic)
        assertEquals(1, harness.cursorInitialized)
    }

    /** 購読が失敗で終わったら記録を変えず、カーソルも置かない（次の契機でやり直す）。 */
    @Test
    fun keepsRecordWhenSubscribeFails() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.operations.results["subscribe:$current"] = FcmTaskResult.FAILED

        harness.sync.reconcile()

        assertNull(harness.record.topic)
        assertEquals(0, harness.cursorInitialized)
    }

    /** 購読が時間内に終わらなかった（FCM の待ち行列に依頼できた）ときは、依頼済みとして記録し、カーソルを置く。 */
    @Test
    fun recordsPendingSubscriptionAsRequested() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.operations.results["subscribe:$current"] = FcmTaskResult.PENDING

        harness.sync.reconcile()

        assertEquals(current, harness.record.topic)
        assertEquals(1, harness.cursorInitialized)
    }

    /** 依頼済みとして記録した購読があとで失敗で終わったら、記録を消して次の突き合わせで購読し直させる。 */
    @Test
    fun lateFailureOfRequestedSubscriptionForgetsRecord() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.operations.results["subscribe:$current"] = FcmTaskResult.PENDING
        harness.sync.reconcile()

        harness.operations.lateFailures.getValue(current).invoke()

        assertNull(harness.record.topic)
    }

    /** あとの失敗が届いたとき、記録がもう別の topic を指していれば、その記録は消さない。 */
    @Test
    fun lateFailureKeepsRecordOfAnotherTopic() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.operations.results["subscribe:$current"] = FcmTaskResult.PENDING
        harness.sync.reconcile()
        harness.record.topic = previous

        harness.operations.lateFailures.getValue(current).invoke()

        assertEquals(previous, harness.record.topic)
    }

    /** 自動の初期化を有効にできなければ、購読せずに戻る。 */
    @Test
    fun doesNotSubscribeWhenAutoInitCannotBeEnabled() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.operations.autoInitSucceeds = false

        harness.sync.reconcile()

        assertEquals(listOf("autoInit:true"), harness.operations.calls)
        assertNull(harness.record.topic)
    }

    /** 購読できても記録を保存できなければ、カーソルを置かない（次の突き合わせで購読し直す）。 */
    @Test
    fun doesNotPlaceCursorWhenRecordCannotBeSaved() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.record.failSave = true

        harness.sync.reconcile()

        assertNull(harness.record.topic)
        assertEquals(0, harness.cursorInitialized)
    }

    /** 前の topic の解除が失敗・時間切れでも、新しい topic の購読へ進んで記録する。 */
    @Test
    fun subscribesEvenWhenPreviousUnsubscribeDoesNotComplete() = runTest {
        listOf(FcmTaskResult.FAILED, FcmTaskResult.PENDING).forEach { unsubscribeResult ->
            val harness = Harness(desired = current, subscribed = previous)
            harness.operations.results["unsubscribe:$previous"] = unsubscribeResult

            harness.sync.reconcile()

            assertEquals(
                listOf("autoInit:true", "unsubscribe:$previous", "subscribe:$current"),
                harness.operations.calls,
                "unsubscribe=$unsubscribeResult",
            )
            assertEquals(current, harness.record.topic, "unsubscribe=$unsubscribeResult")
        }
    }

    /** あるべき topic を失ったら購読を解除し、解除を終えたら記録とカーソルを消して自動の初期化を無効に戻す。 */
    @Test
    fun unsubscribeClearsRecordAndCursor() = runTest {
        val harness = Harness(desired = null, subscribed = previous)

        harness.sync.reconcile()

        assertEquals(listOf("unsubscribe:$previous", "autoInit:false"), harness.operations.calls)
        assertNull(harness.record.topic)
        assertEquals(1, harness.cursorCleared)
    }

    /**
     * 解除が時間内に終わらなかった（依頼できた）ときも記録とカーソルを消す。自動の初期化はその回は無効に戻さず、
     * FCM が次の起動で待ち行列の操作をやり直せるようにする。
     */
    @Test
    fun pendingUnsubscribeClearsRecordButKeepsAutoInit() = runTest {
        val harness = Harness(desired = null, subscribed = previous)
        harness.operations.results["unsubscribe:$previous"] = FcmTaskResult.PENDING

        harness.sync.reconcile()

        assertEquals(listOf("unsubscribe:$previous"), harness.operations.calls)
        assertNull(harness.record.topic)
        assertEquals(1, harness.cursorCleared)
    }

    /** 解除が失敗で終わったときは、記録とカーソルを残して次の契機でやり直す。トークンは消さない。 */
    @Test
    fun keepsRecordWhenUnsubscribeFails() = runTest {
        val harness = Harness(desired = null, subscribed = previous)
        harness.operations.results["unsubscribe:$previous"] = FcmTaskResult.FAILED

        harness.sync.reconcile()

        assertEquals(previous, harness.record.topic)
        assertEquals(0, harness.cursorCleared)
        assertFalse("deleteToken" in harness.operations.calls)
    }

    /** 依頼済みで記録した topic も、あるべき topic が無くなれば、次の突き合わせで解除する。 */
    @Test
    fun requestedSubscriptionIsUnsubscribedWhenNoLongerDesired() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.operations.results["subscribe:$current"] = FcmTaskResult.PENDING
        harness.sync.reconcile()
        harness.desired = null

        harness.sync.reconcile()

        assertTrue("unsubscribe:$current" in harness.operations.calls)
        assertNull(harness.record.topic)
    }

    /** 記録と同じ topic なら購読し直さず、自動の初期化を有効に保ってカーソルだけを置く。 */
    @Test
    fun matchingSubscriptionOnlyInitializesCursor() = runTest {
        val harness = Harness(desired = current, subscribed = current)

        harness.sync.reconcile()

        assertEquals(listOf("autoInit:true"), harness.operations.calls)
        assertEquals(1, harness.cursorInitialized)
    }

    /** 購読するものが無く、購読もしていなければ、自動の初期化を無効に戻し、カーソルを消す。 */
    @Test
    fun nothingToSubscribeDisablesAutoInitAndClearsCursor() = runTest {
        val harness = Harness(desired = null, subscribed = null)

        harness.sync.reconcile()

        assertEquals(listOf("autoInit:false"), harness.operations.calls)
        assertEquals(1, harness.cursorCleared)
    }

    /** FCM のトークンが新しくなったら、記録を消してからの突き合わせで、同じ topic でも購読し直す。 */
    @Test
    fun tokenRefreshResubscribesSameTopic() = runTest {
        val harness = Harness(desired = current, subscribed = current)

        harness.sync.forgetSubscription()
        harness.sync.reconcile()

        assertEquals(listOf("autoInit:true", "subscribe:$current"), harness.operations.calls)
        assertEquals(current, harness.record.topic)
    }

    /** 受信を閉じたあとは、突き合わせ・記録の消去・古い topic の解除のどれも FCM に触れず、記録も変えない。 */
    @Test
    fun doesNothingAfterClose() = runTest {
        val harness = Harness(desired = current, subscribed = previous)
        harness.closed = true

        harness.sync.reconcile()
        harness.sync.forgetSubscription()
        val cleared = harness.sync.unsubscribeStale(previous)

        assertEquals(emptyList(), harness.operations.calls)
        assertEquals(previous, harness.record.topic)
        assertFalse(cleared)
    }

    /** Google Play 開発者サービスが無い端末では、突き合わせも古い topic の解除も FCM に触れず、記録も変えない。 */
    @Test
    fun doesNothingWithoutGooglePlayServices() = runTest {
        listOf(current to null, null to previous, current to previous).forEach { (desired, subscribed) ->
            val harness = Harness(desired = desired, subscribed = subscribed)
            harness.operations.available = false

            harness.sync.reconcile()
            val cleared = harness.sync.unsubscribeStale("upStale000001")

            assertEquals(emptyList(), harness.operations.calls, "desired=$desired subscribed=$subscribed")
            assertEquals(subscribed, harness.record.topic, "desired=$desired subscribed=$subscribed")
            assertFalse(cleared)
        }
    }

    /** 記録を読めなかったときは、FCM に触れずに戻る（次の契機でやり直す）。 */
    @Test
    fun doesNothingWhenRecordIsUnreadable() = runTest {
        val harness = Harness(desired = current, subscribed = null)
        harness.record.failLoad = true

        harness.sync.reconcile()

        assertEquals(emptyList(), harness.operations.calls)
    }

    /**
     * 購読の完了を待っている突き合わせを取り消すと、排他が放され記録は変わらない。続く消去の前半は待たされずに進む。
     */
    @Test
    fun cancellingStuckReconcileReleasesLockForErase() = runTest {
        val harness = Harness(desired = current, subscribed = previous)
        harness.operations.subscribeGate = CompletableDeferred()
        val reconcile = launch { harness.sync.reconcile() }
        runCurrent()

        reconcile.cancelAndJoin()
        assertEquals(previous, harness.record.topic)

        val topic = harness.sync.eraseLocal()

        assertEquals(previous, topic)
        assertNull(harness.record.topic)
    }

    /** 古い topic は解除し、記録がその topic を指していれば記録を消して、突き合わせのやり直しを求める。 */
    @Test
    fun unsubscribeStaleClearsMatchingRecord() = runTest {
        listOf(FcmTaskResult.COMPLETED, FcmTaskResult.PENDING).forEach { unsubscribeResult ->
            val harness = Harness(desired = current, subscribed = previous)
            harness.operations.results["unsubscribe:$previous"] = unsubscribeResult

            val cleared = harness.sync.unsubscribeStale(previous)

            assertTrue(cleared, "unsubscribe=$unsubscribeResult")
            assertNull(harness.record.topic, "unsubscribe=$unsubscribeResult")
        }
    }

    /** 古い topic の解除が失敗で終わったら、記録を変えない。 */
    @Test
    fun unsubscribeStaleKeepsRecordWhenUnsubscribeFails() = runTest {
        val harness = Harness(desired = current, subscribed = previous)
        harness.operations.results["unsubscribe:$previous"] = FcmTaskResult.FAILED

        val cleared = harness.sync.unsubscribeStale(previous)

        assertFalse(cleared)
        assertEquals(previous, harness.record.topic)
    }

    /** 記録が別の topic を指していれば、古い topic を解除しても記録は残す。 */
    @Test
    fun unsubscribeStaleKeepsOtherRecord() = runTest {
        val harness = Harness(desired = current, subscribed = current)

        val cleared = harness.sync.unsubscribeStale(previous)

        assertFalse(cleared)
        assertEquals(listOf("unsubscribe:$previous"), harness.operations.calls)
        assertEquals(current, harness.record.topic)
    }

    /** 解除しようとした topic があるべき topic に戻っていれば、解除しない。 */
    @Test
    fun unsubscribeStaleSkipsDesiredTopic() = runTest {
        val harness = Harness(desired = current, subscribed = current)

        val cleared = harness.sync.unsubscribeStale(current)

        assertFalse(cleared)
        assertEquals(emptyList(), harness.operations.calls)
    }

    /**
     * 消去の前半は記録の topic を返して記録を消し、自動の初期化を無効に戻す。後半はその topic の解除・トークンの削除・
     * インストールの削除を、途中が失敗しても順に行う。
     */
    @Test
    fun eraseReleasesRecordedTopicAfterLocalErase() = runTest {
        val harness = Harness(desired = current, subscribed = current)
        harness.closed = true
        harness.operations.results["unsubscribe:$current"] = FcmTaskResult.FAILED
        harness.operations.results["deleteToken"] = FcmTaskResult.PENDING

        val topic = harness.sync.eraseLocal()
        assertEquals(current, topic)
        assertNull(harness.record.topic)
        assertEquals(listOf("autoInit:false"), harness.operations.calls)

        harness.sync.releaseRemote(topic)

        assertEquals(
            listOf("autoInit:false", "unsubscribe:$current", "deleteToken", "deleteInstallation"),
            harness.operations.calls,
        )
    }

    /**
     * Google Play 開発者サービスが無い端末でも、消去の前半は記録を消して自動の初期化を無効に戻す。後半は購読の解除と
     * トークンの削除をせず、インストールの削除だけを行う。
     */
    @Test
    fun eraseWithoutGooglePlayServices() = runTest {
        val harness = Harness(desired = current, subscribed = current)
        harness.closed = true
        harness.operations.available = false

        val topic = harness.sync.eraseLocal()
        harness.sync.releaseRemote(topic)

        assertEquals(current, topic)
        assertNull(harness.record.topic)
        assertEquals(listOf("autoInit:false", "deleteInstallation"), harness.operations.calls)
    }

    /** 記録を読めないときも、消去の前半は記録を消して自動の初期化を無効に戻し、解除する topic は無いとする。 */
    @Test
    fun eraseWhenRecordIsUnreadable() = runTest {
        val harness = Harness(desired = current, subscribed = current)
        harness.closed = true
        harness.record.failLoad = true

        val topic = harness.sync.eraseLocal()

        assertNull(topic)
        assertNull(harness.record.topic)
        assertEquals(listOf("autoInit:false"), harness.operations.calls)
    }
}
