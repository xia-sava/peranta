package to.sava.peranta.receive

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import to.sava.peranta.net.FakeNtfyClient
import to.sava.peranta.net.FakeNtfyClient.HistoryRequest
import to.sava.peranta.net.NtfyEvent
import to.sava.peranta.net.NtfyHistoryException
import to.sava.peranta.platform.RecordingLogWriter
import to.sava.peranta.platform.recordingLogger
import to.sava.peranta.timeline.ErrorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ntfy が `since` を拒んだときの HTTP ステータス。 */
private const val HTTP_BAD_REQUEST = 400

/** ntfy が一時的に応じられないときの HTTP ステータス。 */
private const val HTTP_SERVICE_UNAVAILABLE = 503

/**
 * FCM で起こされたときに ntfy へ取りに行く処理（[PollCatchUp]、§3.2「FCM 経由」）が、取りに行く位置の決め方・
 * 取り直し・受信処理への受け渡し・カーソルの進め方・呼び出しの直列化を仕様どおりに行うことを検証する。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PollCatchUpTest {

    private val topic = "up0a1b2c3d4e5f"
    private val oldTopic = "up9z8y7x6w5v4u"
    private val nowMillis = 1_783_498_756_789L
    private val nowSeconds = 1_783_498_756L
    private val messageSeconds = 1_783_498_750L

    /** ntfy のメッセージ id の形（英数字 12 文字）をした id。 */
    private fun id(n: Int) = "msg" + n.toString().padStart(9, '0')

    private val m0 = id(0)
    private val m1 = id(1)
    private val m2 = id(2)
    private val m3 = id(3)

    /** 受信処理が返す結果。取りに行く処理はこれを中身を見ずに運ぶ。 */
    private val outcome = ReceiveOutcome.Intercepted

    private fun event(id: String) = NtfyEvent(id = id, time = messageSeconds, topic = topic, message = "envelope-$id")

    private fun events(vararg ids: String) = ids.map(::event)

    private fun afterMessage(id: String) = PollCursor.AfterMessage(topic, id)

    private fun fromTime(seconds: Long) = PollCursor.FromTime(topic, seconds)

    private fun rejected() = NtfyHistoryException(HTTP_BAD_REQUEST, "history fetch failed")

    private fun unavailable() = NtfyHistoryException(HTTP_SERVICE_UNAVAILABLE, "history fetch failed")

    private fun catchUp(
        ntfy: FakeNtfyClient,
        cursors: FakePollCursorStore = FakePollCursorStore(),
        receiveTopic: suspend () -> String? = { topic },
        handleEvent: suspend (NtfyEvent) -> ReceiveOutcome = { outcome },
        log: Logger = Logger.withTag("PollCatchUpTest"),
    ) = PollCatchUp(
        fetchHistory = ntfy::fetchHistory,
        cursorStore = cursors,
        receiveTopic = receiveTopic,
        handleEvent = handleEvent,
        log = log,
        now = { nowMillis },
    )

    // --- 取りに行く位置 ---

    /** カーソルが無ければ、きっかけが運ぶ元メッセージの時刻（UNIX 秒）から取りに行く。 */
    @Test
    fun withoutCursorSinceIsTriggerTime() = runTest {
        val ntfy = FakeNtfyClient()

        catchUp(ntfy).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, "1783498750")), ntfy.historyRequests)
    }

    /** id のカーソルがあれば、きっかけの時刻に依らずその id から取りに行く。 */
    @Test
    fun messageCursorIsUsedAsSince() = runTest {
        val ntfy = FakeNtfyClient()

        catchUp(ntfy, FakePollCursorStore(afterMessage(m0)))
            .catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, m0)), ntfy.historyRequests)
    }

    /** 時刻のカーソルより後の時刻のきっかけでは、カーソルの時刻から取りに行く。 */
    @Test
    fun timeCursorIsUsedWhenTriggerIsLater() = runTest {
        val ntfy = FakeNtfyClient()

        catchUp(ntfy, FakePollCursorStore(fromTime(messageSeconds - 30)))
            .catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, "1783498720")), ntfy.historyRequests)
    }

    /**
     * 時刻のカーソルより前の時刻のきっかけでは、きっかけの時刻から取りに行く。カーソルは端末の時計、
     * きっかけの時刻はサーバの時計によるため、端末の時計が進んでいても取りこぼさない。
     */
    @Test
    fun triggerEarlierThanTimeCursorIsUsedAsSince() = runTest {
        val ntfy = FakeNtfyClient()

        catchUp(ntfy, FakePollCursorStore(fromTime(messageSeconds + 30)))
            .catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, "1783498750")), ntfy.historyRequests)
    }

    /** 時刻のカーソルより前のきっかけの時刻から取りに行って空だったら、その早い方の時刻をカーソルとして保存する。 */
    @Test
    fun emptyFetchFromEarlierTriggerSavesEarlierTime() = runTest {
        val ntfy = FakeNtfyClient()
        val cursors = FakePollCursorStore(fromTime(messageSeconds + 30))

        catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf<PollCursor>(fromTime(messageSeconds)), cursors.saved)
    }

    /** 時刻のカーソルから取りに行って空だったら、カーソルは書き直さない。 */
    @Test
    fun emptyFetchFromTimeCursorKeepsCursor() = runTest {
        val ntfy = FakeNtfyClient()
        val cursors = FakePollCursorStore(fromTime(messageSeconds - 30))

        catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertTrue(cursors.saved.isEmpty())
    }

    /**
     * 形の合わないカーソル（id が ntfy のメッセージ id の形でない、時刻が正でない）は無いものとして扱い、
     * きっかけの時刻から取りに行く。
     */
    @Test
    fun malformedCursorIsIgnored() = runTest {
        for (malformed in listOf<PollCursor>(afterMessage("not-a-message-id"), fromTime(0), fromTime(-1))) {
            val ntfy = FakeNtfyClient()

            catchUp(ntfy, FakePollCursorStore(malformed))
                .catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

            assertEquals(listOf(HistoryRequest(topic, "1783498750")), ntfy.historyRequests, "cursor=$malformed")
        }
    }

    /** 0 以下のきっかけの時刻は無いものとして扱い、カーソルが無ければ取りに行かずに今の時刻を置く。 */
    @Test
    fun nonPositiveTriggerTimeIsIgnored() = runTest {
        for (seconds in listOf(0L, -1L)) {
            val ntfy = FakeNtfyClient()
            val cursors = FakePollCursorStore()

            val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = seconds))

            assertEquals(PollCatchUpResult.CursorInitialized(fromTime(nowSeconds), saved = true), result, "seconds=$seconds")
            assertTrue(ntfy.historyRequests.isEmpty(), "seconds=$seconds")
        }
    }

    /** 別の topic のカーソルは無いものとして扱い、きっかけの時刻から取りに行く。 */
    @Test
    fun cursorForAnotherTopicIsIgnored() = runTest {
        val ntfy = FakeNtfyClient()

        catchUp(ntfy, FakePollCursorStore(PollCursor.AfterMessage(oldTopic, m0)))
            .catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, "1783498750")), ntfy.historyRequests)
    }

    /** きっかけの topic が今の受信 topic と違えば、取りに行かずにその topic を返し、カーソルも触らない。 */
    @Test
    fun staleTriggerTopicIsNotFetched() = runTest {
        val ntfy = FakeNtfyClient()
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = oldTopic, messageEpochSeconds = messageSeconds))

        assertEquals(PollCatchUpResult.StaleTopic(oldTopic), result)
        assertTrue(ntfy.historyRequests.isEmpty())
        assertTrue(cursors.saved.isEmpty())
    }

    /** きっかけが topic を運ばなければ、今の受信 topic を取りに行く。 */
    @Test
    fun triggerWithoutTopicUsesReceiveTopic() = runTest {
        val ntfy = FakeNtfyClient()

        catchUp(ntfy).catchUp(PollTrigger(messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, "1783498750")), ntfy.historyRequests)
    }

    /** 受信 topic が未設定なら、取りに行かずにカーソルも置かない。 */
    @Test
    fun notConfiguredDoesNothing() = runTest {
        val ntfy = FakeNtfyClient()
        val cursors = FakePollCursorStore()

        val result = catchUp(ntfy, cursors, receiveTopic = { null })
            .catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(PollCatchUpResult.NotConfigured, result)
        assertTrue(ntfy.historyRequests.isEmpty())
        assertTrue(cursors.saved.isEmpty())
    }

    /** カーソルもきっかけの時刻も無ければ、取りに行かずに今の時刻（UNIX 秒）をカーソルとして置く。 */
    @Test
    fun withoutCursorAndTriggerTimeCursorIsPlacedAtNow() = runTest {
        val ntfy = FakeNtfyClient()
        val cursors = FakePollCursorStore()

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageId = m1))

        assertEquals(PollCatchUpResult.CursorInitialized(fromTime(nowSeconds), saved = true), result)
        assertTrue(ntfy.historyRequests.isEmpty())
        assertEquals(fromTime(nowSeconds), cursors.cursor)
    }

    /** 今の時刻のカーソルを保存できなかったときは、そのことを結果で区別できる。 */
    @Test
    fun cursorInitializationReportsSaveFailure() = runTest {
        val cursors = FakePollCursorStore().apply { failSave = true }

        val result = catchUp(FakeNtfyClient(), cursors).catchUp(PollTrigger(topic = topic))

        assertEquals(PollCatchUpResult.CursorInitialized(fromTime(nowSeconds), saved = false), result)
    }

    // --- カーソルを読めないとき ---

    /** カーソルを読めなかったときは無いものとして扱い、きっかけの時刻から取りに行く。 */
    @Test
    fun cursorLoadFailureFallsBackToTriggerTime() = runTest {
        val ntfy = FakeNtfyClient()
        val cursors = FakePollCursorStore(afterMessage(m0)).apply { failLoad = true }

        catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, "1783498750")), ntfy.historyRequests)
    }

    /** カーソルを読めなかったときは、取得が空でも、受け取ったイベントがあっても、カーソルを上書きしない。 */
    @Test
    fun cursorLoadFailureDoesNotOverwriteCursor() = runTest {
        for (response in listOf(emptyList<NtfyEvent>(), events(m1))) {
            val ntfy = FakeNtfyClient().apply { respondHistory { response } }
            val cursors = FakePollCursorStore(afterMessage(m0)).apply { failLoad = true }

            catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

            assertTrue(cursors.saved.isEmpty(), "response=${response.map { it.id }}")
        }
    }

    /** カーソルを読めず、きっかけの時刻も無ければ、取りに行かず、カーソルも置かない。 */
    @Test
    fun cursorLoadFailureWithoutTriggerTimeIsUnavailable() = runTest {
        val ntfy = FakeNtfyClient()
        val cursors = FakePollCursorStore(afterMessage(m0)).apply { failLoad = true }

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic))

        assertEquals(PollCatchUpResult.CursorUnavailable, result)
        assertTrue(ntfy.historyRequests.isEmpty())
        assertTrue(cursors.saved.isEmpty())
    }

    // --- 取得の失敗 ---

    /** 取得に失敗したら、何も処理せずにカーソルを動かさず、取得失敗を返す。 */
    @Test
    fun fetchFailureKeepsCursor() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { throw unavailable() } }
        val cursors = FakePollCursorStore(afterMessage(m0))
        val handled = mutableListOf<String>()

        val result = catchUp(ntfy, cursors, handleEvent = { handled.add(it.id); outcome })
            .catchUp(PollTrigger(topic = topic))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertTrue(handled.isEmpty())
        assertTrue(cursors.saved.isEmpty())
        assertEquals(0, cursors.clearCount)
    }

    /** カーソルが無くきっかけの時刻から取りに行っても、取得に失敗したらカーソルを保存しない。 */
    @Test
    fun fetchFailureWithoutCursorSavesNothing() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { throw unavailable() } }
        val cursors = FakePollCursorStore()

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertTrue(cursors.saved.isEmpty())
    }

    /** 応答しない取得は [POLL_FETCH_TIMEOUT] で打ち切り、取得失敗としてカーソルを動かさない。 */
    @Test
    fun fetchTimeoutFails() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { awaitCancellation() } }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertEquals(POLL_FETCH_TIMEOUT.inWholeMilliseconds, currentTime)
        assertTrue(cursors.saved.isEmpty())
    }

    /** 取り直しの取得が応答しなくても打ち切り、取得失敗とする。 */
    @Test
    fun refetchTimeoutFails() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1) }
            respondHistory { awaitCancellation() }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageId = m2))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertEquals((POLL_REFETCH_DELAY + POLL_FETCH_TIMEOUT).inWholeMilliseconds, currentTime)
        assertTrue(cursors.saved.isEmpty())
    }

    /** 取得中のキャンセルは取得失敗に化けず、そのまま伝わり、カーソルは動かさない。 */
    @Test
    fun cancellationDuringFetchIsRethrown() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { throw CancellationException("stopped") } }
        val cursors = FakePollCursorStore(afterMessage(m0))

        assertFailsWith<CancellationException> {
            catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))
        }

        assertTrue(cursors.saved.isEmpty())
        assertEquals(afterMessage(m0), cursors.cursor)
    }

    // --- since を拒まれたとき ---

    /**
     * カーソルの `since` を拒まれたら（HTTP 400）、きっかけの時刻から取り直し、取得できたらカーソルを新しい位置で
     * 置き換える。消してから置くのではなく、取得できてから上書きする。
     */
    @Test
    fun rejectedCursorIsReplacedAfterTriggerTimeFetch() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { throw rejected() }
            respondHistory { events(m1) }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf(HistoryRequest(topic, m0), HistoryRequest(topic, "1783498750")), ntfy.historyRequests)
        assertEquals(0, cursors.clearCount)
        assertEquals("1783498750", assertIs<PollCatchUpResult.Fetched>(result).since)
        assertEquals(listOf<PollCursor>(afterMessage(m1)), cursors.saved)
    }

    /** カーソルを拒まれたあとのきっかけの時刻からの取得が空なら、その時刻をカーソルとして保存する。 */
    @Test
    fun emptyFetchAfterRejectionSavesTriggerTime() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { throw rejected() }
            respondHistory { emptyList() }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))

        catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(fromTime(messageSeconds), cursors.cursor)
    }

    /** カーソルの `since` を拒まれ、きっかけの時刻が無ければ、カーソルを残して取得失敗を返す。 */
    @Test
    fun rejectedCursorWithoutTriggerTimeKeepsCursor() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { throw rejected() } }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertEquals(1, ntfy.historyRequests.size)
        assertEquals(afterMessage(m0), cursors.cursor)
        assertEquals(0, cursors.clearCount)
    }

    /** カーソルの `since` もきっかけの時刻の `since` も拒まれたら、カーソルを残して取得失敗を返す。 */
    @Test
    fun rejectedCursorAndRejectedTriggerTimeKeepCursor() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { throw rejected() }
            respondHistory { throw rejected() }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertEquals(2, ntfy.historyRequests.size)
        assertEquals(afterMessage(m0), cursors.cursor)
        assertTrue(cursors.saved.isEmpty())
        assertEquals(0, cursors.clearCount)
    }

    /** カーソルの `since` を拒まれたあと、きっかけの時刻からの取得にも失敗したら、カーソルを残して取得失敗を返す。 */
    @Test
    fun rejectedCursorAndFailedTriggerTimeFetchKeepCursor() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { throw rejected() }
            respondHistory { throw unavailable() }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertEquals(afterMessage(m0), cursors.cursor)
        assertTrue(cursors.saved.isEmpty())
    }

    /** きっかけの時刻からの `since` を拒まれたら、同じ位置で取り直さず、カーソルも消さずに取得失敗を返す。 */
    @Test
    fun rejectedTriggerTimeIsNotRetried() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { throw rejected() } }
        val cursors = FakePollCursorStore()

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertEquals(1, ntfy.historyRequests.size)
        assertEquals(0, cursors.clearCount)
    }

    // --- 受信処理への受け渡しとカーソルの進め方 ---

    /** 取得したイベントを順に受信処理へ渡し、最後のイベントの id をカーソルとして保存する。 */
    @Test
    fun fetchedEventsAreHandledInOrderAndCursorAdvances() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, m2) } }
        val cursors = FakePollCursorStore(afterMessage(m0))
        val handled = mutableListOf<String>()

        catchUp(ntfy, cursors, handleEvent = { handled.add(it.id); outcome }).catchUp(PollTrigger(topic = topic))

        assertEquals(listOf(m1, m2), handled)
        assertEquals(listOf<PollCursor>(afterMessage(m2)), cursors.saved)
    }

    /** 結果には、受け取った各イベントの受信処理の結果が、受け取った順に入る。 */
    @Test
    fun resultCarriesOutcomeOfEachEvent() = runTest {
        val outcomes = mapOf(
            m1 to ReceiveOutcome.Unreadable(ErrorKind.DECRYPTION),
            m2 to ReceiveOutcome.Intercepted,
        )
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, m2) } }

        val result = catchUp(ntfy, FakePollCursorStore(afterMessage(m0)), handleEvent = { outcomes.getValue(it.id) })
            .catchUp(PollTrigger(topic = topic))

        assertEquals(
            PollCatchUpResult.Fetched(
                since = m0,
                refetched = false,
                triggerAlreadyDelivered = false,
                triggerMessageMissing = false,
                events = listOf(
                    PolledEventResult.Handled(m1, ReceiveOutcome.Unreadable(ErrorKind.DECRYPTION)),
                    PolledEventResult.Handled(m2, ReceiveOutcome.Intercepted),
                ),
            ),
            result,
        )
    }

    /** 1 件の受信処理が例外で落ちても、残りを処理し、カーソルは最後のイベントまで進める。 */
    @Test
    fun handlerFailureDoesNotStopRemainingEventsNorCursor() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, m2, m3) } }
        val cursors = FakePollCursorStore(afterMessage(m0))
        val handled = mutableListOf<String>()

        val result = catchUp(
            ntfy,
            cursors,
            handleEvent = { event ->
                if (event.id == m2) throw IllegalStateException("broken")
                handled.add(event.id)
                outcome
            },
        ).catchUp(PollTrigger(topic = topic))

        assertEquals(listOf(m1, m3), handled)
        assertEquals(
            listOf(
                PolledEventResult.Handled(m1, outcome),
                PolledEventResult.Failed(m2, "IllegalStateException"),
                PolledEventResult.Handled(m3, outcome),
            ),
            assertIs<PollCatchUpResult.Fetched>(result).events,
        )
        assertEquals(afterMessage(m3), cursors.cursor)
    }

    /** 受信処理のキャンセルは握らずに伝え、カーソルは動かさない。 */
    @Test
    fun cancellationInHandlerIsRethrown() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, m2) } }
        val cursors = FakePollCursorStore(afterMessage(m0))

        assertFailsWith<CancellationException> {
            catchUp(ntfy, cursors, handleEvent = { throw CancellationException("stopped") })
                .catchUp(PollTrigger(topic = topic))
        }

        assertTrue(cursors.saved.isEmpty())
    }

    /** id のカーソルから取りに行って取得が空なら、カーソルは動かさない。 */
    @Test
    fun emptyFetchKeepsMessageCursor() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { emptyList() } }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic))

        assertTrue(assertIs<PollCatchUpResult.Fetched>(result).events.isEmpty())
        assertTrue(cursors.saved.isEmpty())
        assertEquals(afterMessage(m0), cursors.cursor)
    }

    /**
     * カーソルが無くきっかけの時刻から取りに行ったときは、取得が空でも、id を持つイベントが無くても、
     * その時刻をカーソルとして保存する。
     */
    @Test
    fun fetchWithoutIdsAndCursorSavesTriggerTime() = runTest {
        for (response in listOf(emptyList<NtfyEvent>(), events(""))) {
            val ntfy = FakeNtfyClient().apply { respondHistory { response } }
            val cursors = FakePollCursorStore()

            catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

            assertEquals(listOf<PollCursor>(fromTime(messageSeconds)), cursors.saved, "response=${response.size}")
        }
    }

    /** カーソルが無くきっかけの時刻から取りに行ったときも、id を持つイベントを受け取れば、最後の id をカーソルにする。 */
    @Test
    fun fetchWithoutCursorSavesLastEventId() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, m2) } }
        val cursors = FakePollCursorStore()

        catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))

        assertEquals(listOf<PollCursor>(afterMessage(m2)), cursors.saved)
    }

    /** id を持たないイベントはカーソルにせず、その前の id を持つイベントをカーソルにする。 */
    @Test
    fun eventWithoutIdIsNotUsedAsCursor() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, "") } }
        val cursors = FakePollCursorStore(afterMessage(m0))

        catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic))

        assertEquals(afterMessage(m1), cursors.cursor)
    }

    /** カーソルを保存できなくても、受け取ったイベントの処理結果は返す。 */
    @Test
    fun cursorSaveFailureStillReturnsFetched() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1) } }
        val cursors = FakePollCursorStore(afterMessage(m0)).apply { failSave = true }

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic))

        assertEquals(listOf(PolledEventResult.Handled(m1, outcome)), assertIs<PollCatchUpResult.Fetched>(result).events)
    }

    /** 呼び出しに渡し先を添えれば、受け取ったイベントはすべてその渡し先へ順に渡り、コンストラクタの渡し先は呼ばれない。 */
    @Test
    fun perCallHandlerReplacesDefaultHandler() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, m2) } }
        val cursors = FakePollCursorStore(afterMessage(m0))
        val perCallOutcome = ReceiveOutcome.Unreadable(ErrorKind.DECRYPTION)
        val handledPerCall = mutableListOf<String>()
        val handledByDefault = mutableListOf<String>()

        val result = catchUp(ntfy, cursors, handleEvent = { handledByDefault.add(it.id); outcome })
            .catchUp(PollTrigger(topic = topic)) { event ->
                handledPerCall.add(event.id)
                perCallOutcome
            }

        assertEquals(listOf(m1, m2), handledPerCall)
        assertTrue(handledByDefault.isEmpty(), "default handler was called: $handledByDefault")
        assertEquals(
            listOf(PolledEventResult.Handled(m1, perCallOutcome), PolledEventResult.Handled(m2, perCallOutcome)),
            assertIs<PollCatchUpResult.Fetched>(result).events,
        )
        assertEquals(afterMessage(m2), cursors.cursor)
    }

    /** 渡し先はその呼び出しだけに効き、渡し先を添えない次の呼び出しはコンストラクタの渡し先へ渡す。 */
    @Test
    fun perCallHandlerAppliesOnlyToThatCall() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1) }
            respondHistory { events(m2) }
        }
        val handledPerCall = mutableListOf<String>()
        val handledByDefault = mutableListOf<String>()
        val poll = catchUp(
            ntfy,
            FakePollCursorStore(afterMessage(m0)),
            handleEvent = { handledByDefault.add(it.id); outcome },
        )

        poll.catchUp(PollTrigger(topic = topic)) { event ->
            handledPerCall.add(event.id)
            outcome
        }
        poll.catchUp(PollTrigger(topic = topic))

        assertEquals(listOf(m1), handledPerCall)
        assertEquals(listOf(m2), handledByDefault)
    }

    // --- 取り直し ---

    /**
     * 元メッセージが 1 回目の取得結果に無ければ、待ってから同じ位置で 1 回だけ取り直す。待ちは
     * [POLL_REFETCH_DELAY] だけ進む。
     */
    @Test
    fun missingTriggerMessageIsRefetchedOnceAfterDelay() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1) }
            respondHistory { events(m1, m2) }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))

        val result = catchUp(ntfy, cursors).catchUp(PollTrigger(topic = topic, messageId = m2))

        assertEquals(listOf(HistoryRequest(topic, m0), HistoryRequest(topic, m0)), ntfy.historyRequests)
        val fetched = assertIs<PollCatchUpResult.Fetched>(result)
        assertEquals(listOf(m1, m2), fetched.events.map { it.messageId })
        assertTrue(fetched.refetched)
        assertFalse(fetched.triggerMessageMissing)
        assertEquals(POLL_REFETCH_DELAY.inWholeMilliseconds, currentTime)
        assertEquals(afterMessage(m2), cursors.cursor)
    }

    /** 取り直したときは 2 回目の結果の順に渡し、1 回目にだけあったイベントはその前に渡す。 */
    @Test
    fun refetchKeepsSecondResultOrderAndPrependsFirstOnly() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1, m2) }
            respondHistory { events(m2, m3) }
        }
        val handled = mutableListOf<String>()

        catchUp(ntfy, FakePollCursorStore(afterMessage(m0)), handleEvent = { handled.add(it.id); outcome })
            .catchUp(PollTrigger(topic = topic, messageId = m3))

        assertEquals(listOf(m1, m2, m3), handled)
    }

    /** 取り直しても元メッセージが無ければ、それ以上は取り直さず、見つからなかったことを返す。 */
    @Test
    fun refetchHappensOnlyOnce() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1) }
            respondHistory { events(m1) }
        }

        val result = catchUp(ntfy, FakePollCursorStore(afterMessage(m0)))
            .catchUp(PollTrigger(topic = topic, messageId = m2))

        assertEquals(2, ntfy.historyRequests.size)
        val fetched = assertIs<PollCatchUpResult.Fetched>(result)
        assertEquals(listOf(m1), fetched.events.map { it.messageId })
        assertTrue(fetched.triggerMessageMissing)
    }

    /** 元メッセージが 1 回目の取得結果にあれば、取り直さない。 */
    @Test
    fun presentTriggerMessageIsNotRefetched() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { events(m1, m2) } }

        val result = catchUp(ntfy, FakePollCursorStore(afterMessage(m0)))
            .catchUp(PollTrigger(topic = topic, messageId = m2))

        assertEquals(1, ntfy.historyRequests.size)
        assertFalse(assertIs<PollCatchUpResult.Fetched>(result).refetched)
        assertEquals(0L, currentTime)
    }

    /** 元メッセージの id が無い、または ntfy のメッセージ id の形でなければ、取り直さず、見つからない扱いにもしない。 */
    @Test
    fun absentOrMalformedTriggerMessageIdIsNotRefetched() = runTest {
        for (messageId in listOf(null, "not-a-message-id")) {
            val ntfy = FakeNtfyClient().apply { respondHistory { events(m1) } }

            val result = catchUp(ntfy, FakePollCursorStore(afterMessage(m0)))
                .catchUp(PollTrigger(topic = topic, messageId = messageId))

            assertEquals(1, ntfy.historyRequests.size, "messageId=$messageId")
            assertFalse(assertIs<PollCatchUpResult.Fetched>(result).triggerMessageMissing, "messageId=$messageId")
        }
    }

    /** 取り直しに失敗したら、1 回目の取得結果も処理せずにカーソルを動かさず、取得失敗を返す。 */
    @Test
    fun refetchFailureFailsWholeCall() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1) }
            respondHistory { throw unavailable() }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))
        val handled = mutableListOf<String>()

        val result = catchUp(ntfy, cursors, handleEvent = { handled.add(it.id); outcome })
            .catchUp(PollTrigger(topic = topic, messageId = m2))

        assertEquals(PollCatchUpResult.FetchFailed, result)
        assertTrue(handled.isEmpty())
        assertEquals(afterMessage(m0), cursors.cursor)
    }

    // --- 受信処理へ渡し終えたメッセージ ---

    /**
     * 先行の呼び出しが取ったメッセージをきっかけにした呼び出しは、待たずに 1 回だけ取りに行き、見つからない扱いに
     * せず、そのメッセージを受信処理へ再び渡さない。取得で新たに見つかったメッセージは渡す。
     */
    @Test
    fun alreadyDeliveredTriggerIsNotRefetchedNorHandledAgain() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1, m2) }
            respondHistory { events(m1, m3) }
        }
        val handled = mutableListOf<String>()
        val catchUp = catchUp(ntfy, FakePollCursorStore(afterMessage(m0)), handleEvent = { handled.add(it.id); outcome })
        catchUp.catchUp(PollTrigger(topic = topic, messageId = m2))

        val result = catchUp.catchUp(PollTrigger(topic = topic, messageId = m1))

        assertEquals(listOf(HistoryRequest(topic, m0), HistoryRequest(topic, m2)), ntfy.historyRequests)
        assertEquals(0L, currentTime)
        val fetched = assertIs<PollCatchUpResult.Fetched>(result)
        assertTrue(fetched.triggerAlreadyDelivered)
        assertFalse(fetched.triggerMessageMissing)
        assertEquals(listOf(m3), fetched.events.map { it.messageId })
        assertEquals(listOf(m1, m2, m3), handled)
    }

    /** カーソルのメッセージをきっかけにした呼び出しは、プロセスをまたいでも取り直さず、見つからない扱いにしない。 */
    @Test
    fun triggerEqualToCursorIsNotRefetched() = runTest {
        val ntfy = FakeNtfyClient().apply { respondHistory { emptyList() } }

        val result = catchUp(ntfy, FakePollCursorStore(afterMessage(m1))).catchUp(PollTrigger(topic = topic, messageId = m1))

        assertEquals(1, ntfy.historyRequests.size)
        val fetched = assertIs<PollCatchUpResult.Fetched>(result)
        assertTrue(fetched.triggerAlreadyDelivered)
        assertFalse(fetched.triggerMessageMissing)
    }

    /** 受信処理が例外で落ちたメッセージは渡し終えたことにせず、次に取得されたら再び渡す。 */
    @Test
    fun failedEventIsHandedAgainNextTime() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1) }
            respondHistory { events(m1) }
        }
        var attempts = 0
        val catchUp = catchUp(
            ntfy,
            FakePollCursorStore(afterMessage(m0)),
            handleEvent = {
                attempts++
                if (attempts == 1) throw IllegalStateException("broken")
                outcome
            },
        )
        catchUp.catchUp(PollTrigger(topic = topic))

        val result = catchUp.catchUp(PollTrigger(topic = topic))

        assertEquals(listOf(PolledEventResult.Handled(m1, outcome)), assertIs<PollCatchUpResult.Fetched>(result).events)
    }

    /** 渡し終えたメッセージの id は [POLL_DELIVERED_ID_CAPACITY] 件までしか覚えず、古いものから忘れる。 */
    @Test
    fun deliveredIdsAreBounded() = runTest {
        val first = (1..POLL_DELIVERED_ID_CAPACITY + 1).map { event(id(it)) }
        val ntfy = FakeNtfyClient().apply {
            respondHistory { first }
            respondHistory { emptyList() }
            respondHistory { emptyList() }
        }
        val catchUp = catchUp(ntfy, FakePollCursorStore(afterMessage(m0)))
        catchUp.catchUp(PollTrigger(topic = topic))

        val result = catchUp.catchUp(PollTrigger(topic = topic, messageId = id(1)))

        assertTrue(assertIs<PollCatchUpResult.Fetched>(result).refetched)
    }

    // --- 直列化と排他 ---

    /**
     * 重なった呼び出しは 1 本ずつ行う。先の呼び出しが取得している間は後の呼び出しは取りに行かず、
     * 後の呼び出しは先の呼び出しが進めたカーソルから取りに行く（古い位置へカーソルを戻さない）。
     */
    @Test
    fun concurrentCallsAreSerialized() = runTest {
        val release = CompletableDeferred<Unit>()
        val ntfy = FakeNtfyClient().apply {
            respondHistory {
                release.await()
                events(m1, m2)
            }
            respondHistory { events(m3) }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))
        val catchUp = catchUp(ntfy, cursors)

        val first = async { catchUp.catchUp(PollTrigger(topic = topic)) }
        val second = async { catchUp.catchUp(PollTrigger(topic = topic)) }
        runCurrent()
        val requestsWhileFirstFetches = ntfy.historyRequests.toList()
        release.complete(Unit)
        first.await()
        second.await()

        assertEquals(listOf(HistoryRequest(topic, m0)), requestsWhileFirstFetches)
        assertEquals(listOf(HistoryRequest(topic, m0), HistoryRequest(topic, m2)), ntfy.historyRequests)
        assertEquals(afterMessage(m3), cursors.cursor)
    }

    /** 起点の初期化は進行中の取得が終わるのを待ち、その取得が進めたカーソルを残す。 */
    @Test
    fun initializeCursorWaitsForCatchUp() = runTest {
        val release = CompletableDeferred<Unit>()
        val ntfy = FakeNtfyClient().apply {
            respondHistory {
                release.await()
                events(m1)
            }
        }
        val cursors = FakePollCursorStore(fromTime(messageSeconds))
        val catchUp = catchUp(ntfy, cursors)

        val fetching = async { catchUp.catchUp(PollTrigger(topic = topic)) }
        val initializing = async { catchUp.initializeCursor() }
        runCurrent()
        val savedWhileFetching = cursors.saved.toList()
        release.complete(Unit)
        fetching.await()

        assertTrue(savedWhileFetching.isEmpty())
        assertEquals(afterMessage(m1), initializing.await())
        assertEquals(listOf<PollCursor>(afterMessage(m1)), cursors.saved)
    }

    /** カーソルの消去は進行中の取得が終わるのを待ち、その取得が進めたカーソルを消す。 */
    @Test
    fun clearCursorWaitsForCatchUp() = runTest {
        val release = CompletableDeferred<Unit>()
        val ntfy = FakeNtfyClient().apply {
            respondHistory {
                release.await()
                events(m1)
            }
        }
        val cursors = FakePollCursorStore(afterMessage(m0))
        val catchUp = catchUp(ntfy, cursors)

        val fetching = async { catchUp.catchUp(PollTrigger(topic = topic)) }
        val clearing = async { catchUp.clearCursor() }
        runCurrent()
        val clearsWhileFetching = cursors.clearCount
        release.complete(Unit)
        fetching.await()
        clearing.await()

        assertEquals(0, clearsWhileFetching)
        assertEquals(listOf<PollCursor>(afterMessage(m1)), cursors.saved)
        assertNull(cursors.cursor)
    }

    /** キャンセルで終わった呼び出しのあとも排他は解放され、次の呼び出しが進む。 */
    @Test
    fun lockIsReleasedAfterCancellation() = runTest {
        val ntfy = FakeNtfyClient().apply {
            respondHistory { throw CancellationException("stopped") }
            respondHistory { events(m1) }
        }
        val catchUp = catchUp(ntfy, FakePollCursorStore(afterMessage(m0)))
        assertFailsWith<CancellationException> { catchUp.catchUp(PollTrigger(topic = topic)) }

        val result = catchUp.catchUp(PollTrigger(topic = topic))

        assertIs<PollCatchUpResult.Fetched>(result)
    }

    /** 例外で終わった呼び出しのあとも排他は解放され、次の呼び出しが進む。 */
    @Test
    fun lockIsReleasedAfterException() = runTest {
        var calls = 0
        val catchUp = catchUp(
            FakeNtfyClient(),
            FakePollCursorStore(afterMessage(m0)),
            receiveTopic = {
                calls++
                if (calls == 1) throw IllegalStateException("config unavailable")
                topic
            },
        )
        assertFailsWith<IllegalStateException> { catchUp.catchUp(PollTrigger(topic = topic)) }

        val result = catchUp.catchUp(PollTrigger(topic = topic))

        assertIs<PollCatchUpResult.Fetched>(result)
    }

    // --- 起点の初期化とカーソルの消去 ---

    /** 起点の初期化は、カーソルが無ければ今の時刻（UNIX 秒）を置いて返す。 */
    @Test
    fun initializeCursorPlacesNow() = runTest {
        val cursors = FakePollCursorStore()

        val placed = catchUp(FakeNtfyClient(), cursors).initializeCursor()

        assertEquals(fromTime(nowSeconds), placed)
        assertEquals(fromTime(nowSeconds), cursors.cursor)
    }

    /** 起点の初期化は、今の受信 topic のカーソルが既にあれば、それを残して返す。 */
    @Test
    fun initializeCursorKeepsCursorForSameTopic() = runTest {
        val cursors = FakePollCursorStore(afterMessage(m0))

        val kept = catchUp(FakeNtfyClient(), cursors).initializeCursor()

        assertEquals(afterMessage(m0), kept)
        assertTrue(cursors.saved.isEmpty())
    }

    /** 起点の初期化は、別の topic のカーソルを今の受信 topic と今の時刻のカーソルで置き換える。 */
    @Test
    fun initializeCursorReplacesCursorForAnotherTopic() = runTest {
        val cursors = FakePollCursorStore(PollCursor.AfterMessage(oldTopic, m0))

        catchUp(FakeNtfyClient(), cursors).initializeCursor()

        assertEquals(fromTime(nowSeconds), cursors.cursor)
    }

    /** 受信 topic が未設定なら、起点の初期化は何もせず null を返す。 */
    @Test
    fun initializeCursorWithoutReceiveTopicDoesNothing() = runTest {
        val cursors = FakePollCursorStore()

        val placed = catchUp(FakeNtfyClient(), cursors, receiveTopic = { null }).initializeCursor()

        assertNull(placed)
        assertTrue(cursors.saved.isEmpty())
    }

    /** カーソルを読めなかったときは、起点の初期化は上書きせず null を返す。 */
    @Test
    fun initializeCursorDoesNotOverwriteUnreadableCursor() = runTest {
        val cursors = FakePollCursorStore(afterMessage(m0)).apply { failLoad = true }

        val placed = catchUp(FakeNtfyClient(), cursors).initializeCursor()

        assertNull(placed)
        assertTrue(cursors.saved.isEmpty())
    }

    /** 置いたカーソルを保存できなかったときは、起点の初期化は null を返す。 */
    @Test
    fun initializeCursorReturnsNullWhenSaveFails() = runTest {
        val cursors = FakePollCursorStore().apply { failSave = true }

        assertNull(catchUp(FakeNtfyClient(), cursors).initializeCursor())
    }

    /** カーソルの消去で、保存したカーソルが消える。 */
    @Test
    fun clearCursorRemovesCursor() = runTest {
        val cursors = FakePollCursorStore(afterMessage(m0))

        catchUp(FakeNtfyClient(), cursors).clearCursor()

        assertNull(cursors.cursor)
    }

    /** カーソルを消せなかったときは、例外がそのまま伝わる。 */
    @Test
    fun clearCursorFailureIsThrown() = runTest {
        val cursors = FakePollCursorStore(afterMessage(m0)).apply { failClear = true }

        assertFailsWith<IllegalStateException> { catchUp(FakeNtfyClient(), cursors).clearCursor() }

        assertEquals(afterMessage(m0), cursors.cursor)
    }

    // --- ログ衛生 ---

    /**
     * どの経路のログにも、受信 topic ときっかけの topic の完全な値と、ntfy のメッセージ id の形でない元メッセージの id は
     * 出ない（§11）。
     */
    @Test
    fun logsKeepTopicsAndMalformedIdsOut() = runTest {
        val writer = RecordingLogWriter()
        val log = recordingLogger(writer, "PollCatchUp")
        val malformedId = "secret-looking-value"
        val ntfy = FakeNtfyClient().apply {
            respondHistory { events(m1) }
            respondHistory { events(m1, m2) }
            respondHistory { throw unavailable() }
            respondHistory { throw rejected() }
            respondHistory { events(m3) }
        }
        val catchUp = catchUp(
            ntfy,
            FakePollCursorStore(afterMessage(m0)),
            handleEvent = { if (it.id == m2) throw IllegalStateException("broken") else outcome },
            log = log,
        )

        catchUp.catchUp(PollTrigger(topic = topic, messageId = m2))
        catchUp.catchUp(PollTrigger(topic = oldTopic, messageId = malformedId))
        catchUp.catchUp(PollTrigger(topic = topic, messageId = malformedId))
        catchUp.catchUp(PollTrigger(topic = topic, messageEpochSeconds = messageSeconds))
        catchUp(FakeNtfyClient(), FakePollCursorStore(), log = log).catchUp(PollTrigger(topic = topic))

        assertTrue(writer.recorded.isNotEmpty(), "no log line was recorded")
        val leaked = writer.recorded.filter { line -> listOf(topic, oldTopic, malformedId).any { line.contains(it) } }
        assertTrue(leaked.isEmpty(), "secret appeared in log: $leaked")
    }

    /** きっかけ・カーソル・古い topic の結果の文字列表現には、topic の完全な値と、形の合わない元メッセージの id は出ない。 */
    @Test
    fun toStringKeepsTopicsAndMalformedIdsOut() {
        val malformedId = "secret-looking-value"
        val rendered = listOf(
            PollTrigger(topic = topic, messageEpochSeconds = messageSeconds, messageId = malformedId),
            afterMessage(m0),
            fromTime(messageSeconds),
            PollCatchUpResult.StaleTopic(oldTopic),
            PollCatchUpResult.CursorInitialized(fromTime(nowSeconds), saved = true),
        ).map { it.toString() }

        val leaked = rendered.filter { text -> listOf(topic, oldTopic, malformedId).any { text.contains(it) } }
        assertTrue(leaked.isEmpty(), "secret appeared in toString: $leaked")
    }
}
