package to.sava.peranta.net

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import to.sava.peranta.platform.RecordingLogWriter
import to.sava.peranta.platform.recordingLogger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * publish は成功するが購読側でマーカーを注入して到達を検証する共通フェイク。
 * publish は [messageId] を、ntfy が応答で返したメッセージ id として返す。
 */
private class SelfTestFakeNtfy(private val messageId: String? = null) : NtfyClient {
    override val connectionState =
        MutableStateFlow(NtfyConnectionState.SUBSCRIBED).asStateFlow()

    data class Published(val topic: String, val body: String, val cache: Boolean)

    val published = mutableListOf<Published>()

    override suspend fun publish(topic: String, body: String, cache: Boolean): String? {
        published.add(Published(topic, body, cache))
        return messageId
    }

    override fun subscribe(topic: String): Flow<NtfyEvent> = emptyFlow()
}

/** publish が指定ステータスで拒否されるフェイク。 */
private class RejectingNtfy(private val status: Int) : NtfyClient {
    override val connectionState =
        MutableStateFlow(NtfyConnectionState.DISCONNECTED).asStateFlow()

    override suspend fun publish(topic: String, body: String, cache: Boolean): String? {
        throw NtfyPublishException(status, "rejected")
    }

    override fun subscribe(topic: String): Flow<NtfyEvent> = emptyFlow()
}

/** publish が一般例外で失敗するフェイク。 */
private class FailingNtfy(private val failureMessage: String = "boom") : NtfyClient {
    override val connectionState =
        MutableStateFlow(NtfyConnectionState.DISCONNECTED).asStateFlow()

    override suspend fun publish(topic: String, body: String, cache: Boolean): String? {
        throw IllegalStateException(failureMessage)
    }

    override fun subscribe(topic: String): Flow<NtfyEvent> = emptyFlow()
}

/** ntfy のメッセージ id の形（英数字 12 文字）をした、publish の応答の id。 */
private const val MARKER_MESSAGE_ID = "MarkerMsg001"

@OptIn(ExperimentalCoroutinesApi::class)
class SelfTestProbeTest {

    /** publish される topic・マーカー本文（固定 nonce）が仕様どおりで、サーバに残さない（cache = false）こと。 */
    @Test
    fun publishesMarkerWithFixedNonceWithoutCache() = runTest {
        val fake = SelfTestFakeNtfy()
        val probe = SelfTestProbe(nonceGen = { "NONCE" })
        val job = async { probe.run(fake, "my-topic") }
        runCurrent()

        val published = fake.published.single()
        assertEquals("my-topic", published.topic)
        assertEquals("peranta-selftest:NONCE", published.body)
        assertFalse(published.cache)

        probe.consumeMarker(published.body)
        job.await()
    }

    /** nonce 一致のマーカーは横取りされ、run は Delivered を返して Done に至ること。 */
    @Test
    fun matchingMarkerYieldsDelivered() = runTest {
        val fake = SelfTestFakeNtfy()
        val probe = SelfTestProbe(nonceGen = { "N" }, now = { 1234L })
        val job = async { probe.run(fake, "t") }
        runCurrent()

        assertTrue(probe.consumeMarker("peranta-selftest:N"))
        assertEquals(SelfTestResult.Delivered, job.await())
        assertEquals(SelfTestStatus.Done(SelfTestResult.Delivered, 1234L), probe.status.value)
    }

    /** 別 nonce のマーカーは破棄（true）されるが完了させず、時間経過で Timeout になること。 */
    @Test
    fun differentNonceIsDiscardedThenTimesOut() = runTest {
        val fake = SelfTestFakeNtfy()
        val probe = SelfTestProbe(nonceGen = { "N" })
        val job = async { probe.run(fake, "t") }
        runCurrent()

        assertTrue(probe.consumeMarker("peranta-selftest:OTHER"))
        advanceUntilIdle()
        assertEquals(SelfTestResult.Timeout, job.await())
    }

    /** マーカー接頭辞で始まらない文字列は横取り対象外（false）であること。 */
    @Test
    fun nonMarkerReturnsFalse() {
        assertFalse(SelfTestProbe().consumeMarker("hello world"))
    }

    /** publish が 403 で拒否されると PublishRejected(403) に分類されること。 */
    @Test
    fun publishRejectedMapsStatus() = runTest {
        val probe = SelfTestProbe()
        assertEquals(SelfTestResult.PublishRejected(403), probe.run(RejectingNtfy(403), "t"))
    }

    /** publish の一般例外は PublishFailed に分類されること。 */
    @Test
    fun generalExceptionMapsToPublishFailed() = runTest {
        val probe = SelfTestProbe()
        assertEquals(SelfTestResult.PublishFailed, probe.run(FailingNtfy(), "t"))
    }

    /** publish の例外メッセージに接続先 URL（完全な topic）があっても、完全な topic はログに出ないこと。 */
    @Test
    fun publishFailureKeepsTopicInExceptionOutOfLog() = runTest {
        val leakedTopic = "topic-never-logged"
        val writer = RecordingLogWriter()
        val probe = SelfTestProbe(log = recordingLogger(writer, "SelfTest"))

        probe.run(FailingNtfy("Request timeout has expired [url=https://h/$leakedTopic]"), leakedTopic)

        assertTrue(writer.recorded.isNotEmpty(), "no log line was recorded")
        assertTrue(writer.recorded.none { it.contains(leakedTopic) }, "topic appeared in log: ${writer.recorded}")
    }

    /** マーカーが到達しないまま timeout 経過で Timeout になること。 */
    @Test
    fun timesOutWhenNoMarker() = runTest {
        val probe = SelfTestProbe()
        assertEquals(SelfTestResult.Timeout, probe.run(SelfTestFakeNtfy(), "t"))
    }

    /** 実行中の再入は publish を二重発行せず、進行中の状態も壊さないこと。 */
    @Test
    fun rerunWhileRunningDoesNotPublishTwice() = runTest {
        val fake = SelfTestFakeNtfy()
        val probe = SelfTestProbe(nonceGen = { "N" })
        val job = async { probe.run(fake, "t") }
        runCurrent()
        assertEquals(SelfTestStatus.Running, probe.status.value)

        assertEquals(SelfTestResult.Timeout, probe.run(fake, "t"))
        assertEquals(1, fake.published.size)
        assertEquals(SelfTestStatus.Running, probe.status.value)

        probe.consumeMarker("peranta-selftest:N")
        assertEquals(SelfTestResult.Delivered, job.await())
    }

    /** 実行中に外部からキャンセルされても状態が Running に固着せず、元の状態へ戻ること。 */
    @Test
    fun cancellationRestoresPreviousStatus() = runTest {
        val fake = SelfTestFakeNtfy()
        val probe = SelfTestProbe(nonceGen = { "N" })
        val job = async { probe.run(fake, "t") }
        runCurrent()
        assertEquals(SelfTestStatus.Running, probe.status.value)

        job.cancel()
        runCurrent()
        assertEquals(SelfTestStatus.NotRun, probe.status.value)
    }

    /** 状態が NotRun → Running（実行中）→ Done と遷移すること。 */
    @Test
    fun statusTransitionsThroughRunningToDone() = runTest {
        val fake = SelfTestFakeNtfy()
        val probe = SelfTestProbe(nonceGen = { "N" }, now = { 7L })
        assertEquals(SelfTestStatus.NotRun, probe.status.value)

        val job = async { probe.run(fake, "t") }
        runCurrent()
        assertEquals(SelfTestStatus.Running, probe.status.value)

        probe.consumeMarker("peranta-selftest:N")
        job.await()
        assertEquals(SelfTestStatus.Done(SelfTestResult.Delivered, 7L), probe.status.value)
    }

    /** 待機中は、publish の応答にあったメッセージ id を待機中のマーカーの id として示し、終われば示さないこと。 */
    @Test
    fun awaitedMessageIdIsPublishedIdWhileRunning() = runTest {
        val probe = SelfTestProbe(nonceGen = { "N" })
        assertNull(probe.awaitedMessageId)

        val job = async { probe.run(SelfTestFakeNtfy(messageId = MARKER_MESSAGE_ID), "t") }
        runCurrent()
        assertEquals(MARKER_MESSAGE_ID, probe.awaitedMessageId)

        advanceUntilIdle()
        job.await()
        assertNull(probe.awaitedMessageId)
    }

    /** 応答から id を読めなかった publish（null）では、待機中でもマーカーの id を示さないこと。 */
    @Test
    fun awaitedMessageIdIsAbsentWhenPublishReturnedNoId() = runTest {
        val probe = SelfTestProbe(nonceGen = { "N" })
        val job = async { probe.run(SelfTestFakeNtfy(messageId = null), "t") }
        runCurrent()

        assertEquals(SelfTestStatus.Running, probe.status.value)
        assertNull(probe.awaitedMessageId)

        advanceUntilIdle()
        assertEquals(SelfTestResult.Timeout, job.await())
    }

    /** 待機中のマーカーの id で到達を確かめると、run は Delivered を返して Done に至ること。 */
    @Test
    fun confirmArrivalWithAwaitedIdYieldsDelivered() = runTest {
        val probe = SelfTestProbe(nonceGen = { "N" }, now = { 42L })
        val job = async { probe.run(SelfTestFakeNtfy(messageId = MARKER_MESSAGE_ID), "t") }
        runCurrent()

        probe.confirmArrival(MARKER_MESSAGE_ID)

        assertEquals(SelfTestResult.Delivered, job.await())
        assertEquals(SelfTestStatus.Done(SelfTestResult.Delivered, 42L), probe.status.value)
    }

    /** 待機中のマーカーの id と違う id で到達を確かめても完了させず、時間経過で Timeout になること。 */
    @Test
    fun confirmArrivalWithOtherIdIsIgnored() = runTest {
        val probe = SelfTestProbe(nonceGen = { "N" })
        val job = async { probe.run(SelfTestFakeNtfy(messageId = MARKER_MESSAGE_ID), "t") }
        runCurrent()

        probe.confirmArrival("OtherMsg0001")
        runCurrent()
        assertEquals(SelfTestStatus.Running, probe.status.value)

        advanceUntilIdle()
        assertEquals(SelfTestResult.Timeout, job.await())
    }

    /** 待機中のマーカーが無いときに到達を確かめても、状態を変えないこと。 */
    @Test
    fun confirmArrivalWithoutPendingDoesNothing() {
        val probe = SelfTestProbe()

        probe.confirmArrival(MARKER_MESSAGE_ID)

        assertEquals(SelfTestStatus.NotRun, probe.status.value)
    }

    /** 既定（Desktop）の待ち時間は 5 秒で、5 秒たったところで Timeout になること。 */
    @Test
    fun defaultTimeoutIsFiveSeconds() = runTest {
        val probe = SelfTestProbe()

        assertEquals(SelfTestResult.Timeout, probe.run(SelfTestFakeNtfy(), "t"))
        assertEquals(5.seconds, SELF_TEST_TIMEOUT)
        assertEquals(SELF_TEST_TIMEOUT.inWholeMilliseconds, currentTime)
    }

    /** Android の待ち時間（10 秒）を渡したプローブは、既定の 5 秒を過ぎても待ち続け、10 秒たったところで Timeout になること。 */
    @Test
    fun fcmTimeoutWaitsTenSeconds() = runTest {
        val probe = SelfTestProbe(timeout = FCM_SELF_TEST_TIMEOUT)
        val job = async { probe.run(SelfTestFakeNtfy(messageId = MARKER_MESSAGE_ID), "t") }

        advanceTimeBy(FCM_SELF_TEST_TIMEOUT - 1.milliseconds)
        runCurrent()
        assertEquals(SelfTestStatus.Running, probe.status.value)

        assertEquals(SelfTestResult.Timeout, job.await())
        assertEquals(10.seconds, FCM_SELF_TEST_TIMEOUT)
        assertEquals(FCM_SELF_TEST_TIMEOUT.inWholeMilliseconds, currentTime)
    }
}
