package to.sava.peranta.receive

import kotlinx.coroutines.test.runTest
import to.sava.peranta.crypto.MessageCipher
import to.sava.peranta.crypto.generateKey
import to.sava.peranta.model.AppRuleSettings
import to.sava.peranta.model.AttachmentKind
import to.sava.peranta.model.AttachmentRef
import to.sava.peranta.model.BlobEnc
import to.sava.peranta.model.CommandAckPayload
import to.sava.peranta.model.CommandOutcome
import to.sava.peranta.model.CommandPayload
import to.sava.peranta.model.CommandType
import to.sava.peranta.model.FilePayload
import to.sava.peranta.model.MessagePayload
import to.sava.peranta.model.NotificationPayload
import to.sava.peranta.model.Payload
import to.sava.peranta.model.encodeEnvelope
import to.sava.peranta.net.FakeNtfyClient
import to.sava.peranta.net.NtfyEvent
import to.sava.peranta.send.CommandDelivery
import to.sava.peranta.timeline.FakeTimelineFile
import to.sava.peranta.timeline.JsonlTimelineStore
import to.sava.peranta.timeline.ReceivedNotification
import to.sava.peranta.timeline.TimelineFeed
import to.sava.peranta.timeline.TimelineItem
import to.sava.peranta.timeline.TimelineStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 重複排除キーを [SeenIdStore] へ記録し、プロセスの再起動（新しいパイプラインと [ReceivePipeline.loadHistory]）を
 * またいで重複を捨てることを検証する（§3.4）。再起動の前後で同じ [FakeSeenIdStore] を渡して再現する。
 */
class SeenIdPersistenceTest {

    private val start = 10_000L
    private val deviceId = "phone"
    private val cipher = MessageCipher(generateKey(), "k1")
    private val notificationKey = "0|com.example|1|null|10"

    /** 実行したコマンドを記録する実行器。[onExecute] は記録の前に呼ぶ。 */
    private class RecordingExecutor(
        private val onExecute: suspend (command: String) -> Unit = {},
    ) : CommandExecutor {
        val calls = mutableListOf<String>()

        private suspend fun executed(command: String) {
            onExecute(command)
            calls.add(command)
        }

        override suspend fun dismiss(notificationKey: String) = executed("dismiss")
        override suspend fun invokeAction(notificationKey: String, actionIndex: Int) = executed("invokeAction")
        override suspend fun reply(notificationKey: String, actionIndex: Int, text: String) = executed("reply")
        override suspend fun muteApp(packageName: String) = executed("muteApp")
        override suspend fun unmuteApp(packageName: String) = executed("unmuteApp")
        override suspend fun setAppRule(packageName: String, settings: AppRuleSettings) = executed("setAppRule")
    }

    private fun timelineStore(): TimelineStore = JsonlTimelineStore(FakeTimelineFile())

    private fun pipeline(
        seenIdStore: SeenIdStore,
        timelineStore: TimelineStore = timelineStore(),
        executor: CommandExecutor? = null,
        now: Long = start,
        onItemAppended: (TimelineItem) -> Unit = {},
    ) = ReceivePipeline(
        FakeNtfyClient(), cipher, TimelineFeed(timelineStore), deviceId,
        commandExecutor = executor,
        now = { now },
        onItemAppended = onItemAppended,
        seenIdStore = seenIdStore,
    )

    private fun reply(id: String = "cmd1"): CommandPayload = CommandPayload(
        id = id,
        from = "desk",
        to = deviceId,
        sentAtEpochMillis = start,
        command = CommandType.REPLY,
        targetNotificationKey = notificationKey,
        actionIndex = 0,
        replyText = "了解",
        expiresAtEpochMillis = start + CommandDelivery.IMMEDIATE.ttlMillis,
    )

    /** 失効時刻を持たない dismiss。状態同期なので送信から時間が経っても失効しない（§3.4）。 */
    private fun dismiss(id: String = "cmd1"): CommandPayload = CommandPayload(
        id = id,
        from = "desk",
        to = deviceId,
        sentAtEpochMillis = start,
        command = CommandType.DISMISS,
        targetNotificationKey = notificationKey,
    )

    private fun notification(id: String = "n1"): NotificationPayload = NotificationPayload(
        id = id,
        from = "desk",
        to = "*",
        sentAtEpochMillis = start,
        packageName = "com.example",
        appName = "Example",
        title = "Title",
        text = "Body",
        notificationKey = notificationKey,
        postedAtEpochMillis = start,
    )

    private fun receivedNotification(id: String): ReceivedNotification =
        ReceivedNotification(id = id, timestampEpochMillis = start, payload = notification(id))

    private fun message(): MessagePayload = MessagePayload(
        id = "msg1",
        from = "desk",
        to = "*",
        sentAtEpochMillis = start,
        text = "会議は 15 時からです",
        fromName = "desk",
    )

    private fun file(): FilePayload = FilePayload(
        id = "f1",
        from = "desk",
        to = "*",
        sentAtEpochMillis = start,
        attachments = listOf(
            AttachmentRef(
                blobId = "blob-1",
                url = "https://peranta.example.com/file/abc",
                fileName = "photo.jpg",
                mimeType = "image/jpeg",
                sizeBytes = 2048,
                kind = AttachmentKind.IMAGE,
                enc = BlobEnc(keyId = "k1", saltBase64 = "AAAAAAAAAAAAAAAAAAAAAA==", chunkSize = 1_048_576, totalChunks = 1),
            ),
        ),
        postedAtEpochMillis = start,
    )

    private fun commandAck(): CommandAckPayload = CommandAckPayload(
        id = "ack1",
        from = "desk",
        to = deviceId,
        sentAtEpochMillis = start,
        commandId = "cmd9",
        command = CommandType.INVOKE_ACTION,
        outcome = CommandOutcome.EXECUTED,
    )

    private suspend fun eventFor(payload: Payload): NtfyEvent =
        NtfyEvent(id = "e", time = start, topic = "t", message = encodeEnvelope(cipher.seal(payload)))

    /** 実行した返信コマンドは、再起動のあとに同じものが届いても実行しない（返信の二重送信を防ぐ）。 */
    @Test
    fun commandIsNotExecutedAgainAfterRestart() = runTest {
        val seenIds = FakeSeenIdStore()
        val before = RecordingExecutor()
        pipeline(seenIds, executor = before).handleEvent(eventFor(reply()))

        val after = RecordingExecutor()
        val restarted = pipeline(seenIds, executor = after)
        restarted.loadHistory()
        restarted.handleEvent(eventFor(reply()))

        assertEquals(listOf("reply"), before.calls)
        assertTrue(after.calls.isEmpty())
    }

    /**
     * タイムラインから消した通知は、起動時の剪定で履歴から落ち、再起動のあとに読み戻されない。
     * 同じものが再び届いてもタイムラインへ戻らず、知らせ（onItemAppended）も出さない。
     */
    @Test
    fun hiddenNotificationDoesNotReturnAfterRestart() = runTest {
        val seenIds = FakeSeenIdStore()
        val timeline = timelineStore()
        val first = pipeline(seenIds, timeline)
        first.handleEvent(eventFor(notification()))
        first.hideFromTimeline("n1")
        timeline.prune(now = start)

        val appended = mutableListOf<TimelineItem>()
        val restarted = pipeline(seenIds, timeline, onItemAppended = { appended.add(it) })
        restarted.loadHistory()
        restarted.handleEvent(eventFor(notification()))

        assertTrue(restarted.items.value.isEmpty())
        assertTrue(appended.isEmpty())
        assertTrue(timeline.loadAll().isEmpty())
    }

    /**
     * 改版（§4.3.1）の重複排除キー（id と版の組）が履歴に無い状態でも、再起動のあとに同じ改版が届いたら
     * タイムラインへ載せず、知らせ（onItemAppended）も出さない。履歴に無い状態は、空の履歴で再現する。
     */
    @Test
    fun revisionKeyIsDedupedAfterRestartWithoutHistory() = runTest {
        val seenIds = FakeSeenIdStore()
        pipeline(seenIds).handleEvent(eventFor(notification().copy(revision = 1)))

        val emptyTimeline = timelineStore()
        val appended = mutableListOf<TimelineItem>()
        val restarted = pipeline(seenIds, emptyTimeline, onItemAppended = { appended.add(it) })
        restarted.loadHistory()
        restarted.handleEvent(eventFor(notification().copy(revision = 1)))

        assertTrue(restarted.items.value.isEmpty())
        assertTrue(appended.isEmpty())
        assertTrue(emptyTimeline.loadAll().isEmpty())
    }

    /** 記録してから保持時間（[SEEN_ID_RETENTION_MILLIS]）を過ぎたキーは読み込まれず、同じコマンドは再び実行される。 */
    @Test
    fun idPastRetentionIsNotLoaded() = runTest {
        val seenIds = FakeSeenIdStore()
        pipeline(seenIds, executor = RecordingExecutor()).handleEvent(eventFor(dismiss()))

        val after = RecordingExecutor()
        val restarted = pipeline(seenIds, executor = after, now = start + SEEN_ID_RETENTION_MILLIS + 1)
        restarted.loadHistory()
        restarted.handleEvent(eventFor(dismiss()))

        assertEquals(listOf("dismiss"), after.calls)
    }

    /** 保持時間ちょうどのキーはまだ読み込まれ、同じコマンドは実行されない。 */
    @Test
    fun idAtRetentionBoundaryIsStillLoaded() = runTest {
        val seenIds = FakeSeenIdStore()
        pipeline(seenIds, executor = RecordingExecutor()).handleEvent(eventFor(dismiss()))

        val after = RecordingExecutor()
        val restarted = pipeline(seenIds, executor = after, now = start + SEEN_ID_RETENTION_MILLIS)
        restarted.loadHistory()
        restarted.handleEvent(eventFor(dismiss()))

        assertTrue(after.calls.isEmpty())
    }

    /** コマンドのキーは実行の前に記録される（実行器の中から見て、既に記録が残っている）。 */
    @Test
    fun commandIsRecordedBeforeExecution() = runTest {
        val seenIds = FakeSeenIdStore()
        val recordedAtExecution = mutableListOf<List<String>>()
        val executor = RecordingExecutor(onExecute = { recordedAtExecution.add(seenIds.recordedIds) })

        pipeline(seenIds, executor = executor).handleEvent(eventFor(reply()))

        assertEquals(listOf(listOf("cmd1")), recordedAtExecution)
    }

    /** 実行が想定外の例外で中断しても、コマンドのキーの記録は残る（再起動のあとに再び実行しない）。 */
    @Test
    fun commandRecordRemainsWhenExecutionThrows() = runTest {
        val seenIds = FakeSeenIdStore()
        val executor = RecordingExecutor(onExecute = { throw IllegalStateException("killed") })

        assertFailsWith<IllegalStateException> {
            pipeline(seenIds, executor = executor).handleEvent(eventFor(reply()))
        }

        assertEquals(listOf("cmd1"), seenIds.recordedIds)
    }

    /** 記録の失効時刻は、記録した時刻から保持時間（[SEEN_ID_RETENTION_MILLIS]）後になる。 */
    @Test
    fun recordExpiresAfterRetention() = runTest {
        val seenIds = FakeSeenIdStore()

        pipeline(seenIds, executor = RecordingExecutor()).handleEvent(eventFor(reply()))

        assertEquals(listOf("cmd1" to start + SEEN_ID_RETENTION_MILLIS), seenIds.records)
    }

    /** 通知（改版は id と版の組）・ファイル・メッセージ・コマンドへの応答も、重複排除キーを記録する。 */
    @Test
    fun otherPayloadKindsAreRecorded() = runTest {
        val seenIds = FakeSeenIdStore()
        val p = pipeline(seenIds)

        p.handleEvent(eventFor(notification()))
        p.handleEvent(eventFor(notification().copy(revision = 1)))
        p.handleEvent(eventFor(file()))
        p.handleEvent(eventFor(message()))
        p.handleEvent(eventFor(commandAck()))

        assertEquals(listOf("n1", "n1#1", "f1", "msg1", "ack1"), seenIds.recordedIds)
    }

    /** 重複として捨てたものは記録し直さない。 */
    @Test
    fun duplicateIsNotRecordedAgain() = runTest {
        val seenIds = FakeSeenIdStore()
        val p = pipeline(seenIds)

        p.handleEvent(eventFor(notification()))
        p.handleEvent(eventFor(notification()))

        assertEquals(listOf("n1"), seenIds.recordedIds)
    }

    /** コマンド以外は処理を終えてから記録するため、処理が途中で例外になった通知は記録されない（再び届けば処理し直す）。 */
    @Test
    fun notificationIsNotRecordedWhenProcessingThrows() = runTest {
        val seenIds = FakeSeenIdStore()
        val p = pipeline(seenIds, onItemAppended = { throw IllegalStateException("killed") })

        assertFailsWith<IllegalStateException> { p.handleEvent(eventFor(notification())) }

        assertTrue(seenIds.recordedIds.isEmpty())
    }

    /** 記録に失敗してもコマンドは実行し、同じプロセスの中では重複を捨て続ける。 */
    @Test
    fun recordFailureStillExecutesCommandOnce() = runTest {
        val seenIds = FakeSeenIdStore().apply { failRecord = true }
        val executor = RecordingExecutor()
        val p = pipeline(seenIds, executor = executor)

        p.handleEvent(eventFor(reply()))
        p.handleEvent(eventFor(reply()))

        assertEquals(listOf("reply"), executor.calls)
    }

    /** 通知の記録に失敗しても、通知はタイムラインへ載って知らせが出て、同じプロセスの中では重複を捨て続ける。 */
    @Test
    fun recordFailureStillAppendsNotificationOnce() = runTest {
        val seenIds = FakeSeenIdStore().apply { failRecord = true }
        val appended = mutableListOf<TimelineItem>()
        val p = pipeline(seenIds, onItemAppended = { appended.add(it) })

        p.handleEvent(eventFor(notification()))
        p.handleEvent(eventFor(notification()))

        assertEquals(listOf("n1"), p.items.value.map { it.id })
        assertEquals(listOf("n1"), appended.map { it.id })
    }

    /** 記録を読めなくても起動は止まらず、履歴による重複排除は効く。 */
    @Test
    fun loadFailureKeepsHistoryDedupe() = runTest {
        val seenIds = FakeSeenIdStore().apply { failLoad = true }
        val timeline = timelineStore().apply { append(receivedNotification("n1")) }
        val appended = mutableListOf<TimelineItem>()
        val p = pipeline(seenIds, timeline, onItemAppended = { appended.add(it) })

        p.loadHistory()
        p.handleEvent(eventFor(notification()))

        assertTrue(appended.isEmpty())
        assertEquals(1, timeline.loadAll().size)
    }

    /**
     * 履歴だけで重複排除の上限（[DEDUPE_CAPACITY]）が埋まっていても、記録から読んだキーは淘汰されない。
     * 履歴の先頭にあるキーが記録にもあるとき、記録から読んだほかのキーに押し出されずに残る。
     */
    @Test
    fun persistedIdSurvivesEvictionByFullHistory() = runTest {
        val timeline = timelineStore()
        timeline.append(receivedNotification("x"))
        repeat(DEDUPE_CAPACITY - 1) { timeline.append(receivedNotification("h$it")) }
        val seenIds = FakeSeenIdStore().apply {
            records.add("x" to start + SEEN_ID_RETENTION_MILLIS)
            records.add("p" to start + SEEN_ID_RETENTION_MILLIS)
        }
        val p = pipeline(seenIds, timeline)
        p.loadHistory()
        val linesBefore = timeline.loadAll().size

        p.handleEvent(eventFor(notification("x")))

        assertEquals(linesBefore, timeline.loadAll().size)
    }
}
