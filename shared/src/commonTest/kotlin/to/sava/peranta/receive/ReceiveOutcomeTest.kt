package to.sava.peranta.receive

import kotlinx.coroutines.test.runTest
import to.sava.peranta.crypto.MessageCipher
import to.sava.peranta.crypto.generateKey
import to.sava.peranta.model.AppRuleSettings
import to.sava.peranta.model.CommandAckPayload
import to.sava.peranta.model.CommandOutcome
import to.sava.peranta.model.CommandPayload
import to.sava.peranta.model.CommandType
import to.sava.peranta.model.ENVELOPE_VERSION
import to.sava.peranta.model.NotificationPayload
import to.sava.peranta.model.Payload
import to.sava.peranta.model.PresencePayload
import to.sava.peranta.model.encodeEnvelope
import to.sava.peranta.net.FakeNtfyClient
import to.sava.peranta.net.NtfyEvent
import to.sava.peranta.send.CommandDelivery
import to.sava.peranta.timeline.ErrorKind
import to.sava.peranta.timeline.FakeTimelineFile
import to.sava.peranta.timeline.JsonlTimelineStore
import to.sava.peranta.timeline.ReceivedNotification
import to.sava.peranta.timeline.TimelineFeed
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [ReceivePipeline.handleEvent] が返す処理結果（[ReceiveOutcome]）が、受信 1 件の扱いを区別し、
 * 復号できたものには payload の id・種別名・送信時刻・改版番号を添えることを検証する。
 */
class ReceiveOutcomeTest {

    private val now = 10_000L
    private val nowSeconds = now / 1000
    private val sentAt = now - 100
    private val deviceId = "desk"
    private val keyBytes = generateKey()
    private val cipher = MessageCipher(keyBytes, "k1")

    /** 呼ばれた操作を数えるだけの実行器。[failWith] を渡すと、操作のたびにその例外を投げる。 */
    private class CountingExecutor(private val failWith: Exception? = null) : CommandExecutor {
        var calls = 0

        private fun executed() {
            calls++
            failWith?.let { throw it }
        }

        override suspend fun dismiss(notificationKey: String) = executed()
        override suspend fun invokeAction(notificationKey: String, actionIndex: Int) = executed()
        override suspend fun reply(notificationKey: String, actionIndex: Int, text: String) = executed()
        override suspend fun muteApp(packageName: String) = executed()
        override suspend fun unmuteApp(packageName: String) = executed()
        override suspend fun setAppRule(packageName: String, settings: AppRuleSettings) = executed()
    }

    private fun pipeline(
        commandExecutor: CommandExecutor? = null,
        interceptRawMessage: (String) -> Boolean = { false },
    ) = ReceivePipeline(
        FakeNtfyClient(), cipher, TimelineFeed(JsonlTimelineStore(FakeTimelineFile())), deviceId,
        commandExecutor = commandExecutor,
        now = { now },
        interceptRawMessage = interceptRawMessage,
    )

    private fun notification(to: String = "*", expiresAt: Long? = null, revision: Int = 0) = NotificationPayload(
        id = "n1",
        from = "phone",
        to = to,
        sentAtEpochMillis = sentAt,
        packageName = "com.example",
        appName = "Example",
        title = "Title",
        text = "Body",
        notificationKey = "0|com.example|1|null|10",
        postedAtEpochMillis = sentAt,
        expiresAtEpochMillis = expiresAt,
        revision = revision,
    )

    private fun muteCommand() = CommandPayload(
        id = "cmd1",
        from = "phone",
        to = deviceId,
        sentAtEpochMillis = sentAt,
        command = CommandType.MUTE_APP,
        packageName = "com.example",
    )

    private fun presence() = PresencePayload(
        id = "p1",
        from = "phone",
        to = "*",
        sentAtEpochMillis = sentAt,
        deviceName = "Phone",
        endpoint = "https://ntfy.example.com/up0123456789",
    )

    private fun commandAck() = CommandAckPayload(
        id = "ack1",
        from = "phone",
        to = deviceId,
        sentAtEpochMillis = sentAt,
        commandId = "cmd9",
        command = CommandType.INVOKE_ACTION,
        outcome = CommandOutcome.EXECUTED,
    )

    private fun event(message: String) = NtfyEvent(id = "e", time = nowSeconds, topic = "t", message = message)

    private suspend fun eventFor(payload: Payload, sealCipher: MessageCipher = cipher): NtfyEvent =
        event(encodeEnvelope(sealCipher.seal(payload)))

    private fun notificationSummary(revision: Int = 0) =
        ReceivedPayloadSummary(id = "n1", typeName = "NotificationPayload", sentAtEpochMillis = sentAt, revision = revision)

    private fun commandSummary(id: String = "cmd1", sentAtEpochMillis: Long = sentAt) =
        ReceivedPayloadSummary(id = id, typeName = "CommandPayload", sentAtEpochMillis = sentAtEpochMillis, revision = null)

    /** 初めて届いた通知は、処理したもの（Processed）として id・種別名・送信時刻・改版番号とともに返る。 */
    @Test
    fun newNotificationIsProcessed() = runTest {
        val outcome = pipeline().handleEvent(eventFor(notification()))

        assertEquals(ReceiveOutcome.Processed(notificationSummary()), outcome)
    }

    /** 同じ通知の 2 回目は重複（Duplicate）として返る。 */
    @Test
    fun secondDeliveryIsDuplicate() = runTest {
        val p = pipeline()
        p.handleEvent(eventFor(notification()))

        val outcome = p.handleEvent(eventFor(notification()))

        assertEquals(ReceiveOutcome.Duplicate(notificationSummary()), outcome)
    }

    /**
     * 新しい改版が載ったあとに届いた古い改版は、載っている新しい改版を守って捨てるが、初めて届いたものを
     * 処理した結果として Processed で返る（§4.3.1）。
     */
    @Test
    fun supersededRevisionIsProcessed() = runTest {
        val p = pipeline()
        p.handleEvent(eventFor(notification(revision = 2)))

        val outcome = p.handleEvent(eventFor(notification(revision = 1)))

        assertEquals(ReceiveOutcome.Processed(notificationSummary(revision = 1)), outcome)
        assertEquals(2, ((p.items.value.single() as ReceivedNotification).payload as NotificationPayload).revision)
    }

    /** 失効した通知は失効（Expired）として返る。 */
    @Test
    fun expiredNotificationIsExpired() = runTest {
        val outcome = pipeline().handleEvent(eventFor(notification(expiresAt = now - 1)))

        assertEquals(ReceiveOutcome.Expired(notificationSummary()), outcome)
    }

    /** 失効時刻を持たない即時操作のコマンドも、送信から即時操作の猶予を過ぎていれば失効（Expired）として返る（§3.4）。 */
    @Test
    fun immediateCommandWithoutExpiryIsExpiredAfterGrace() = runTest {
        val sentLongAgo = now - CommandDelivery.IMMEDIATE.ttlMillis - 1
        val command = CommandPayload(
            id = "cmd2",
            from = "phone",
            to = deviceId,
            sentAtEpochMillis = sentLongAgo,
            command = CommandType.INVOKE_ACTION,
            targetNotificationKey = "0|com.example|1|null|10",
            actionIndex = 0,
        )

        val outcome = pipeline(commandExecutor = CountingExecutor()).handleEvent(eventFor(command))

        assertEquals(ReceiveOutcome.Expired(commandSummary(id = "cmd2", sentAtEpochMillis = sentLongAgo)), outcome)
    }

    /** 他の端末宛ての通知は自分宛てでない（NotForMe）として返る。 */
    @Test
    fun notificationForAnotherDeviceIsNotForMe() = runTest {
        val outcome = pipeline().handleEvent(eventFor(notification(to = "someone-else")))

        assertEquals(ReceiveOutcome.NotForMe(notificationSummary()), outcome)
    }

    /** 生メッセージの検査で取り除いたもの（自己疎通テストのマーカー等）は Intercepted として返り、payload は持たない。 */
    @Test
    fun interceptedRawMessageIsIntercepted() = runTest {
        val outcome = pipeline(interceptRawMessage = { true }).handleEvent(eventFor(notification()))

        assertEquals(ReceiveOutcome.Intercepted, outcome)
        assertNull(outcome.payload)
    }

    /** 処理できない受信の 1 例と、そのとき返るべきエラーの種別。 */
    private class UnreadableCase(val name: String, val kind: ErrorKind, val event: suspend () -> NtfyEvent)

    /**
     * 解析できない・開けない・復号できない・種別を知らない受信は、それぞれのエラーの種別を添えた Unreadable として
     * 返り、payload は持たない。
     */
    @Test
    fun unreadableEventsCarryErrorKind() = runTest {
        val cases = listOf(
            UnreadableCase("malformed envelope", ErrorKind.ENVELOPE_DECODE) { event("not-json-at-all") },
            UnreadableCase("newer envelope version", ErrorKind.UNSUPPORTED_ENVELOPE_VERSION) {
                event(encodeEnvelope(cipher.seal(notification()).copy(v = ENVELOPE_VERSION + 1)))
            },
            UnreadableCase("key id mismatch", ErrorKind.KEY_ID_MISMATCH) {
                eventFor(notification(), sealCipher = MessageCipher(keyBytes, "k2"))
            },
            UnreadableCase("tampered ciphertext", ErrorKind.DECRYPTION) {
                val envelope = cipher.seal(notification())
                val bytes = Base64.decode(envelope.ciphertext).also { it[0] = (it[0].toInt() xor 0x01).toByte() }
                event(encodeEnvelope(envelope.copy(ciphertext = Base64.encode(bytes))))
            },
            UnreadableCase("unknown payload type", ErrorKind.UNKNOWN_TYPE) {
                event(encodeEnvelope(cipher.sealPlaintext("""{"type":"bogus","id":"x","from":"a","to":"*","sentAtEpochMillis":1}""")))
            },
        )

        for (case in cases) {
            val outcome = pipeline().handleEvent(case.event())

            assertEquals(ReceiveOutcome.Unreadable(case.kind), outcome, case.name)
            assertNull(outcome.payload, case.name)
        }
    }

    /** タイムラインに載せない種別（presence）は何もしなかったもの（Ignored）として返り、改版番号は持たない。 */
    @Test
    fun presenceIsIgnored() = runTest {
        val outcome = pipeline().handleEvent(eventFor(presence()))

        assertEquals(
            ReceiveOutcome.Ignored(
                ReceivedPayloadSummary(id = "p1", typeName = "PresencePayload", sentAtEpochMillis = sentAt, revision = null),
            ),
            outcome,
        )
    }

    /** コマンドを実行しない端末に届いたコマンドは Ignored として返る。 */
    @Test
    fun commandWithoutExecutorIsIgnored() = runTest {
        val outcome = pipeline(commandExecutor = null).handleEvent(eventFor(muteCommand()))

        assertEquals(ReceiveOutcome.Ignored(commandSummary()), outcome)
    }

    /** 実行したコマンドは Processed、同じコマンドの 2 回目は実行せず Duplicate として返る。 */
    @Test
    fun executedCommandIsProcessedAndRepeatIsDuplicate() = runTest {
        val executor = CountingExecutor()
        val p = pipeline(commandExecutor = executor)

        val first = p.handleEvent(eventFor(muteCommand()))
        val second = p.handleEvent(eventFor(muteCommand()))

        assertEquals(ReceiveOutcome.Processed(commandSummary()), first)
        assertEquals(ReceiveOutcome.Duplicate(commandSummary()), second)
        assertEquals(1, executor.calls)
    }

    /** 実行に失敗したコマンドも、届いたものを処理した結果として Processed で返る。 */
    @Test
    fun failedCommandIsProcessed() = runTest {
        val executor = CountingExecutor(failWith = CommandExecutionException("failed"))

        val outcome = pipeline(commandExecutor = executor).handleEvent(eventFor(muteCommand()))

        assertEquals(ReceiveOutcome.Processed(commandSummary()), outcome)
    }

    /** 自端末が送ったコマンドへの応答は Processed として返る。 */
    @Test
    fun commandAckIsProcessed() = runTest {
        val outcome = pipeline().handleEvent(eventFor(commandAck()))

        assertEquals(
            ReceiveOutcome.Processed(
                ReceivedPayloadSummary(id = "ack1", typeName = "CommandAckPayload", sentAtEpochMillis = sentAt, revision = null),
            ),
            outcome,
        )
    }
}
