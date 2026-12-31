package to.sava.peranta

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.crypto.generateKey
import to.sava.peranta.model.AttachmentKind
import to.sava.peranta.model.AttachmentRef
import to.sava.peranta.model.BlobEnc
import to.sava.peranta.model.FilePayload
import to.sava.peranta.model.MessagePayload
import to.sava.peranta.model.NotificationActionDetail
import to.sava.peranta.model.NotificationPayload
import to.sava.peranta.send.FakeTimelineStore
import to.sava.peranta.timeline.ErrorItem
import to.sava.peranta.timeline.ErrorKind
import to.sava.peranta.timeline.ReceivedFile
import to.sava.peranta.timeline.ReceivedMessage
import to.sava.peranta.timeline.ReceivedNotification
import to.sava.peranta.timeline.TimelineFeed
import to.sava.peranta.toast.ReceivedNotificationToast
import to.sava.peranta.toast.ToastResult
import to.sava.peranta.toast.Toaster
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 受信ファイル・受信メッセージ・エラーのトーストクリックが前面化＋スクロール（onToastClicked）へ
 * 配線されていることを検証する（§3.3）。「消す」ボタン押下（ButtonDismiss）は何もしないことも確認する。
 * あわせて、改版による表示中のトーストの差し替え（§4.3.1）への配線も確かめる。
 */
class DesktopReceiverToastClickTest {

    private val attachmentsDir: File = Files.createTempDirectory("peranta-toast-click-test").toFile()

    @AfterTest
    fun cleanup() {
        attachmentsDir.deleteRecursively()
    }

    /** [result] を即答するフェイク。表示内容は [shown] に、差し替えたトーストの id は [updatedIds] に記録する。 */
    private class FixedResultToaster(private val result: ToastResult) : Toaster {
        @Volatile
        var shown: ReceivedNotificationToast? = null
        val shownIds = ConcurrentLinkedQueue<String>()
        val updatedIds = ConcurrentLinkedQueue<String>()
        override suspend fun show(item: ReceivedNotificationToast): ToastResult {
            shown = item
            shownIds.add(item.id)
            return result
        }
        val closedIds = ConcurrentLinkedQueue<String>()
        override suspend fun close(id: String) {
            closedIds.add(id)
        }
        override suspend fun update(item: ReceivedNotificationToast) {
            updatedIds.add(item.id)
        }
    }

    private fun testConfig(): PerantaConfig = PerantaConfig(
        deviceId = "recv-device",
        sharedKeyBase64 = Base64.encode(generateKey()),
        keyId = "k1",
        controlTopic = null,
    )

    private fun receiver(toaster: Toaster, clicked: ConcurrentLinkedQueue<String>) = testDesktopReceiver(
        attachmentsDir = attachmentsDir,
        config = testConfig(),
        toaster = toaster,
        onToastClicked = { clicked.add(it) },
    )

    private val filePayload = FilePayload(
        id = "file-1",
        from = "phone",
        to = "*",
        sentAtEpochMillis = 1000L,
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
        postedAtEpochMillis = 1000L,
    )

    private val messagePayload = MessagePayload(
        id = "msg-1",
        from = "phone",
        to = "*",
        sentAtEpochMillis = 1000L,
        text = "hello",
    )

    /** クリックした結果が非同期で反映されるまで待つ。届かなければタイムアウトで失敗する。 */
    private fun awaitClicked(clicked: ConcurrentLinkedQueue<String>) = runBlocking {
        withTimeout(5_000) {
            while (clicked.isEmpty()) delay(20)
        }
    }

    /** トースト表示が完了する（[FixedResultToaster.shown] が埋まる）まで待ってから、少し猶予を置く。 */
    private fun awaitShownThenSettle(toaster: FixedResultToaster) = runBlocking {
        withTimeout(1_000) {
            while (toaster.shown == null) delay(20)
        }
        delay(50)
    }

    @Test
    fun receivedFileToastClickTriggersOnToastClicked() {
        val clicked = ConcurrentLinkedQueue<String>()
        val receiver = receiver(FixedResultToaster(ToastResult.Clicked), clicked)
        try {
            receiver.handleAppended(ReceivedFile(id = "file-1", timestampEpochMillis = 1000L, payload = filePayload))
            awaitClicked(clicked)
            assertEquals(listOf("file-1"), clicked.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    @Test
    fun receivedMessageToastClickTriggersOnToastClicked() {
        val clicked = ConcurrentLinkedQueue<String>()
        val receiver = receiver(FixedResultToaster(ToastResult.Clicked), clicked)
        try {
            receiver.handleAppended(ReceivedMessage(id = "msg-1", timestampEpochMillis = 1000L, payload = messagePayload))
            awaitClicked(clicked)
            assertEquals(listOf("msg-1"), clicked.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    @Test
    fun errorItemToastClickTriggersOnToastClicked() {
        val clicked = ConcurrentLinkedQueue<String>()
        val receiver = receiver(FixedResultToaster(ToastResult.Clicked), clicked)
        try {
            receiver.handleAppended(
                ErrorItem(id = "err-1", timestampEpochMillis = 1000L, message = "boom", kind = ErrorKind.OTHER),
            )
            awaitClicked(clicked)
            assertEquals(listOf("err-1"), clicked.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 「消す」ボタン押下（ButtonDismiss）はメッセージ・ファイルトーストでは何もしない（§3.3）。 */
    @Test
    fun receivedFileToastButtonDismissDoesNothing() {
        val clicked = ConcurrentLinkedQueue<String>()
        val toaster = FixedResultToaster(ToastResult.ButtonDismiss)
        val receiver = receiver(toaster, clicked)
        try {
            receiver.handleAppended(ReceivedFile(id = "file-2", timestampEpochMillis = 1000L, payload = filePayload))
            awaitShownThenSettle(toaster)
            assertTrue(clicked.isEmpty())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 入力の要るアクション（インライン返信）を押すと、タイムラインで返信を開く要求になる（§3.3）。 */
    @Test
    fun toastReplyActionRequestsTimelineReply() {
        val replies = ConcurrentLinkedQueue<Pair<String, Int>>()
        val toaster = FixedResultToaster(ToastResult.ButtonAction(index = 1))
        val receiver = testDesktopReceiver(
            attachmentsDir = attachmentsDir,
            config = testConfig(),
            toaster = toaster,
            onToastReplyRequested = { itemId, index -> replies.add(itemId to index) },
        )
        try {
            receiver.handleAppended(
                ReceivedNotification(
                    id = replyNotification.id,
                    timestampEpochMillis = 1000L,
                    payload = replyNotification,
                ),
            )
            runBlocking {
                withTimeout(5_000) {
                    while (replies.isEmpty()) delay(20)
                }
            }
            assertEquals(listOf("notif-1" to 1), replies.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 受信時の通知を OFF にした端末では、受信アイテムのトーストを出さず、エラーのトーストだけを出す（§3.3）。 */
    @Test
    fun notifyOnReceiveOffShowsOnlyErrorToasts() {
        val toaster = FixedResultToaster(ToastResult.Clicked)
        val receiver = testDesktopReceiver(
            attachmentsDir = attachmentsDir,
            config = testConfig().copy(notifyOnReceive = false),
            toaster = toaster,
        )
        try {
            receiver.handleAppended(ReceivedMessage(id = "msg-1", timestampEpochMillis = 1000L, payload = messagePayload))
            receiver.handleAppended(
                ErrorItem(id = "err-1", timestampEpochMillis = 1000L, message = "boom", kind = ErrorKind.OTHER),
            )
            awaitShownThenSettle(toaster)
            assertEquals(listOf("err-1"), toaster.shownIds.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 元通知が既に消えている受信通知は、トーストを出さない（§3.3）。 */
    @Test
    fun sourceDismissedNotificationShowsNoToast() {
        val toaster = FixedResultToaster(ToastResult.Clicked)
        val receiver = receiver(toaster, ConcurrentLinkedQueue())
        try {
            receiver.handleAppended(
                ReceivedNotification(
                    id = replyNotification.id,
                    timestampEpochMillis = 1000L,
                    payload = replyNotification,
                    sourceDismissed = true,
                ),
            )
            receiver.handleAppended(
                ErrorItem(id = "err-1", timestampEpochMillis = 1000L, message = "boom", kind = ErrorKind.OTHER),
            )
            awaitShownThenSettle(toaster)
            assertEquals(listOf("err-1"), toaster.shownIds.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 警告の取り下げはタイムラインとトーストの両方へ及び、取り下げた警告は後からトーストに出ない（§3.4）。 */
    @Test
    fun withdrawnWarningIsClosedAndNotShownAgain() {
        val toaster = FixedResultToaster(ToastResult.Clicked)
        val feed = TimelineFeed(FakeTimelineStore())
        val receiver = testDesktopReceiver(attachmentsDir, testConfig(), toaster = toaster, feed = feed)
        try {
            val warning = runBlocking {
                assertNotNull(feed.appendError(ErrorKind.COMMAND_UNACKNOWLEDGED, "応答がありません", 1000L))
                    .also { receiver.withdrawCommandProblem(it.id) }
            }
            receiver.handleAppended(warning)
            receiver.handleAppended(
                ErrorItem(id = "err-1", timestampEpochMillis = 1000L, message = "boom", kind = ErrorKind.OTHER),
            )
            awaitShownThenSettle(toaster)

            assertEquals(listOf(warning.copy(withdrawn = true)), feed.items.value)
            assertEquals(listOf(warning.id), toaster.closedIds.toList())
            assertEquals(listOf("err-1"), toaster.shownIds.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 表示内容が変わった改版は、表示中のトーストの差し替え（[Toaster.update]）へ回る（§3.3 / §4.3.1）。 */
    @Test
    fun displayChangingRevisionUpdatesToast() {
        val toaster = FixedResultToaster(ToastResult.Clicked)
        val receiver = receiver(toaster, ConcurrentLinkedQueue())
        try {
            val previous = ReceivedNotification(
                id = replyNotification.id,
                timestampEpochMillis = 1000L,
                payload = replyNotification,
            )
            receiver.handleUpdated(previous, previous.copy(payload = replyNotification.copy(text = "おやすみ", revision = 1)))
            runBlocking {
                withTimeout(5_000) {
                    while (toaster.updatedIds.isEmpty()) delay(20)
                }
            }
            assertEquals(listOf("notif-1"), toaster.updatedIds.toList())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 元通知が既に消えている受信通知の改版では、トーストを差し替えない（§3.3）。 */
    @Test
    fun sourceDismissedRevisionDoesNotUpdateToast() {
        val toaster = FixedResultToaster(ToastResult.Clicked)
        val receiver = receiver(toaster, ConcurrentLinkedQueue())
        try {
            val previous = ReceivedNotification(
                id = replyNotification.id,
                timestampEpochMillis = 1000L,
                payload = replyNotification,
                sourceDismissed = true,
            )
            receiver.handleUpdated(previous, previous.copy(payload = replyNotification.copy(text = "おやすみ", revision = 1)))
            receiver.handleAppended(
                ErrorItem(id = "err-1", timestampEpochMillis = 1000L, message = "boom", kind = ErrorKind.OTHER),
            )
            awaitShownThenSettle(toaster)
            assertTrue(toaster.updatedIds.isEmpty())
        } finally {
            runBlocking { receiver.close() }
        }
    }

    /** 発出元で完結するアクションと、この端末で入力するアクションを 1 件ずつ持つ通知。 */
    private val replyNotification = NotificationPayload(
        id = "notif-1",
        from = "phone",
        to = "*",
        sentAtEpochMillis = 1000L,
        packageName = "com.example.chat",
        appName = "Chat",
        title = "相手",
        text = "こんばんは",
        notificationKey = "0|com.example.chat|1|null|10",
        actions = listOf("既読にする", "返信"),
        actionDetails = listOf(
            NotificationActionDetail(opensActivity = false),
            NotificationActionDetail(hasRemoteInput = true),
        ),
        postedAtEpochMillis = 1000L,
    )
}
