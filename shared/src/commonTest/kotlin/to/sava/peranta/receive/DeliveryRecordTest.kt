package to.sava.peranta.receive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import to.sava.peranta.crypto.MessageCipher
import to.sava.peranta.crypto.generateKey
import to.sava.peranta.model.NotificationPayload
import to.sava.peranta.model.PerantaJson
import to.sava.peranta.model.encodeEnvelope
import to.sava.peranta.net.FakeNtfyClient
import to.sava.peranta.net.NtfyEvent
import to.sava.peranta.platform.RecordingLogWriter
import to.sava.peranta.platform.recordingLogger
import to.sava.peranta.timeline.ErrorKind
import to.sava.peranta.timeline.FakeTimelineFile
import to.sava.peranta.timeline.JsonlTimelineStore
import to.sava.peranta.timeline.TimelineFeed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 通知のタイトル。記録に現れてはならない。 */
private const val TITLE_MARKER = "title-never-recorded"

/** 通知の本文。記録に現れてはならない。 */
private const val TEXT_MARKER = "text-never-recorded"

/** 通知を出したアプリのパッケージ名。記録に現れてはならない。 */
private const val PACKAGE_MARKER = "com.example.packagenotrecorded"

/** 受信 topic。記録に現れてはならない。 */
private const val TOPIC_MARKER = "upTopicNeverRecorded01"

/**
 * 受信経路の計測の記録（[DeliveryRecord]、§3.2「受信経路の計測」・§11）の組み立てと、記録に本文・タイトル・
 * パッケージ名・topic が入らないこと、記録の失敗が呼び出し側を止めないこと（[DeliveryRecorder]）を検証する。
 */
class DeliveryRecordTest {

    private val now = 10_000L
    private val sentAt = now - 100

    private val summary =
        ReceivedPayloadSummary(id = "n1", typeName = "NotificationPayload", sentAtEpochMillis = sentAt, revision = 2)

    private val fetched = PollCatchUpResult.Fetched(
        since = "100",
        refetched = true,
        triggerAlreadyDelivered = false,
        triggerMessageMissing = true,
        events = emptyList(),
    )

    /** 受信処理の結果は、それぞれの種別として記録する。 */
    @Test
    fun outcomesMapToTheirKinds() {
        listOf(
            ReceiveOutcome.Processed(summary) to DeliveryOutcome.PROCESSED,
            ReceiveOutcome.Duplicate(summary) to DeliveryOutcome.DUPLICATE,
            ReceiveOutcome.Expired(summary) to DeliveryOutcome.EXPIRED,
            ReceiveOutcome.NotForMe(summary) to DeliveryOutcome.NOT_FOR_ME,
            ReceiveOutcome.Ignored(summary) to DeliveryOutcome.IGNORED,
            ReceiveOutcome.Intercepted to DeliveryOutcome.INTERCEPTED,
            ReceiveOutcome.Unreadable(ErrorKind.DECRYPTION) to DeliveryOutcome.UNREADABLE,
        ).forEach { (outcome, kind) -> assertEquals(kind, deliveryOutcomeOf(outcome), "outcome=$outcome") }
    }

    /** 復号できたメッセージの記録は、経路・受けた時刻・結果に、payload の id・改版・種別名・送った時刻を添える。 */
    @Test
    fun messageRecordCarriesPayloadSummary() {
        val record = receivedMessageRecordOf(DeliveryRoute.FCM, now, ReceiveOutcome.Duplicate(summary))

        assertEquals(
            ReceivedMessageRecord(
                receivedAtEpochMillis = now,
                route = DeliveryRoute.FCM,
                outcome = DeliveryOutcome.DUPLICATE,
                payloadId = "n1",
                revision = 2,
                typeName = "NotificationPayload",
                sentAtEpochMillis = sentAt,
            ),
            record,
        )
    }

    /** 復号に至らなかったメッセージの記録は、payload の要約を持たない。 */
    @Test
    fun messageRecordWithoutPayloadHasNoSummary() {
        listOf(ReceiveOutcome.Intercepted, ReceiveOutcome.Unreadable(ErrorKind.ENVELOPE_DECODE)).forEach { outcome ->
            val record = receivedMessageRecordOf(DeliveryRoute.UNIFIED_PUSH, now, outcome)

            assertNull(record.payloadId, "outcome=$outcome")
            assertNull(record.revision, "outcome=$outcome")
            assertNull(record.typeName, "outcome=$outcome")
            assertNull(record.sentAtEpochMillis, "outcome=$outcome")
        }
    }

    /** 取りに行った結果は、それぞれの種別として記録する。想定外の例外（null）は失敗とする。 */
    @Test
    fun catchUpResultsMapToTheirKinds() {
        listOf(
            fetched to WakeResult.FETCHED,
            PollCatchUpResult.FetchFailed to WakeResult.FETCH_FAILED,
            PollCatchUpResult.CursorUnavailable to WakeResult.CURSOR_UNAVAILABLE,
            PollCatchUpResult.CursorInitialized(PollCursor.FromTime("t", 1), saved = true) to WakeResult.CURSOR_INITIALIZED,
            PollCatchUpResult.NotConfigured to WakeResult.NOT_CONFIGURED,
            PollCatchUpResult.StaleTopic("t") to WakeResult.STALE_TOPIC,
            null to WakeResult.FAILED,
        ).forEach { (result, kind) -> assertEquals(kind, wakeResultOf(result), "result=$result") }
    }

    /** 取得できた 1 回の記録は、取り直し・元メッセージ不在・渡し終えていたかの印と、元メッセージの時刻を残す。 */
    @Test
    fun wakeRecordCarriesFetchedFlags() {
        val record = fcmWakeRecordOf(
            receivedAtEpochMillis = now,
            source = WakeSource.FCM,
            trigger = PollTrigger(messageEpochSeconds = 9),
            result = fetched,
            priority = FcmPriority.NORMAL,
            originalPriority = FcmPriority.HIGH,
            fcmSentAtEpochMillis = now - 500,
        )

        assertEquals(
            FcmWakeRecord(
                receivedAtEpochMillis = now,
                source = WakeSource.FCM,
                result = WakeResult.FETCHED,
                messageEpochSeconds = 9,
                priority = FcmPriority.NORMAL,
                originalPriority = FcmPriority.HIGH,
                fcmSentAtEpochMillis = now - 500,
                refetched = true,
                triggerMessageMissing = true,
                triggerAlreadyDelivered = false,
            ),
            record,
        )
    }

    /** 取得できなかった 1 回の記録は、取得の印を立てない。0 以下の元メッセージの時刻は無いものとして残さない。 */
    @Test
    fun wakeRecordOfUnfetchedResultHasNoFlagsAndDropsNonPositiveTime() {
        val record = fcmWakeRecordOf(now, WakeSource.FCM, PollTrigger(messageEpochSeconds = 0), PollCatchUpResult.FetchFailed)

        assertNull(record.messageEpochSeconds)
        assertFalse(record.refetched)
        assertFalse(record.triggerMessageMissing)
        assertFalse(record.triggerAlreadyDelivered)
    }

    /** 記録は種別の名前を添えた JSON にでき、読み戻すと同じ記録になる。 */
    @Test
    fun recordsRoundTripThroughJson() {
        val records = listOf(
            fcmWakeRecordOf(now, WakeSource.DEBUG_POLL, PollTrigger(), PollCatchUpResult.NotConfigured),
            receivedMessageRecordOf(DeliveryRoute.UNIFIED_PUSH, now, ReceiveOutcome.Processed(summary)),
        )

        records.forEach { record ->
            val line = PerantaJson.encodeToString(DeliveryRecord.serializer(), record)
            assertEquals(record, PerantaJson.decodeFromString(DeliveryRecord.serializer(), line))
        }
    }

    /** 受信処理へ渡した経路は、どの値もそれぞれの保存名で書き出され、読み戻すと同じ記録になる。 */
    @Test
    fun routesUseTheirSavedNames() {
        val savedNames = mapOf(
            DeliveryRoute.UNIFIED_PUSH to "unifiedPush",
            DeliveryRoute.FCM to "fcm",
            DeliveryRoute.RETRY to "retry",
            DeliveryRoute.PERIODIC to "periodic",
        )
        assertEquals(DeliveryRoute.entries.toSet(), savedNames.keys)

        savedNames.forEach { (route, savedName) ->
            val record = receivedMessageRecordOf(route, now, ReceiveOutcome.Processed(summary))

            val line = PerantaJson.encodeToString(DeliveryRecord.serializer(), record)

            assertTrue(line.contains("\"route\":\"$savedName\""), line)
            assertEquals(record, PerantaJson.decodeFromString(DeliveryRecord.serializer(), line))
        }
    }

    /** 起こしたものは、どの値もそれぞれの保存名で書き出され、読み戻すと同じ記録になる。 */
    @Test
    fun wakeSourcesUseTheirSavedNames() {
        val savedNames = mapOf(
            WakeSource.FCM to "fcm",
            WakeSource.DEBUG_POLL to "debugPoll",
            WakeSource.PERIODIC to "periodic",
        )
        assertEquals(WakeSource.entries.toSet(), savedNames.keys)

        savedNames.forEach { (source, savedName) ->
            val record = fcmWakeRecordOf(now, source, PollTrigger(messageEpochSeconds = 9), fetched)

            val line = PerantaJson.encodeToString(DeliveryRecord.serializer(), record)

            assertTrue(line.contains("\"source\":\"$savedName\""), line)
            assertEquals(record, PerantaJson.decodeFromString(DeliveryRecord.serializer(), line))
        }
    }

    /** topic の違うきっかけで起こされた 1 回の記録に、きっかけの topic も結果が持つ topic も入らない。 */
    @Test
    fun wakeRecordKeepsTopicOut() {
        val record = fcmWakeRecordOf(
            receivedAtEpochMillis = now,
            source = WakeSource.FCM,
            trigger = PollTrigger(topic = TOPIC_MARKER, messageEpochSeconds = 9, messageId = "Ab3dE6gH9jK2"),
            result = PollCatchUpResult.StaleTopic(TOPIC_MARKER),
        )

        val line = PerantaJson.encodeToString(DeliveryRecord.serializer(), record)

        assertFalse(line.contains(TOPIC_MARKER), line)
    }

    /**
     * 受信処理へ渡した通知の記録に、タイトル・本文・パッケージ名と、イベントの topic が入らない。どちらの経路でも同じ。
     * 受信処理の結果から組み立てた記録を JSON にして確かめる。
     */
    @Test
    fun messageRecordKeepsBodyPackageAndTopicOut() = runTest {
        val cipher = MessageCipher(generateKey(), "k1")
        val pipeline = ReceivePipeline(
            FakeNtfyClient(),
            cipher,
            TimelineFeed(JsonlTimelineStore(FakeTimelineFile())),
            "tablet",
            now = { now },
        )
        val payload = NotificationPayload(
            id = "n1",
            from = "phone",
            to = "*",
            sentAtEpochMillis = sentAt,
            packageName = PACKAGE_MARKER,
            appName = "Example",
            title = TITLE_MARKER,
            text = TEXT_MARKER,
            notificationKey = "0|$PACKAGE_MARKER|1|null|10",
            postedAtEpochMillis = sentAt,
        )
        val event = NtfyEvent(
            id = "Ab3dE6gH9jK2",
            time = now / 1000,
            topic = TOPIC_MARKER,
            message = encodeEnvelope(cipher.seal(payload)),
        )

        val lines = DeliveryRoute.entries.map { route ->
            val record = receivedMessageRecordOf(route, now, pipeline.handleEvent(event))
            PerantaJson.encodeToString(DeliveryRecord.serializer(), record)
        }

        val markers = listOf(TITLE_MARKER, TEXT_MARKER, PACKAGE_MARKER, TOPIC_MARKER)
        assertTrue(lines.none { line -> markers.any { line.contains(it) } }, "leaked: $lines")
        assertTrue(lines.all { it.contains("\"payloadId\":\"n1\"") }, "payload id is expected: $lines")
    }

    /**
     * 置き場への記録に失敗しても、置き場を用意できなくても、例外を投げずにログに残して戻る（受信処理を止めない）。
     */
    @Test
    fun recorderLogsAndSwallowsFailures() = runTest {
        listOf<() -> DeliveryRecordStore>(
            { FailingStore(IllegalStateException("disk full")) },
            { throw IllegalStateException("no files dir") },
        ).forEachIndexed { index, store ->
            val writer = RecordingLogWriter()
            val recorder = DeliveryRecorder(store, recordingLogger(writer, "DeliveryRecorder"))

            recorder.record(receivedMessageRecordOf(DeliveryRoute.FCM, now, ReceiveOutcome.Processed(summary)))

            assertTrue(writer.recorded.any { it.contains("failed to record delivery") }, "case=$index ${writer.recorded}")
        }
    }

    /** 取り消しは失敗として飲み込まず、そのまま伝える。 */
    @Test
    fun recorderPropagatesCancellation() = runTest {
        val recorder = DeliveryRecorder({ FailingStore(CancellationException("cancelled")) })

        assertFailsWith<CancellationException> {
            recorder.record(receivedMessageRecordOf(DeliveryRoute.FCM, now, ReceiveOutcome.Processed(summary)))
        }
    }

    /** 追記のたびに [error] を投げる置き場。 */
    private class FailingStore(private val error: Exception) : DeliveryRecordStore {
        override suspend fun append(record: DeliveryRecord) = throw error
        override suspend fun loadRecent(now: Long): List<DeliveryRecord> = emptyList()
    }
}
