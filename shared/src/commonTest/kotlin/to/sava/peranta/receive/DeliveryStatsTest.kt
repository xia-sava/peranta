package to.sava.peranta.receive

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 1 時間のミリ秒。 */
private const val HOUR = 60 * 60 * 1000L

/** 1 日のミリ秒。 */
private const val DAY = 24 * HOUR

/**
 * 受信経路の計測の集計（[deliveryStats]、§10.5）を検証する。期間の境界、引き下げの判定、debug ビルド限定の受け口の
 * 除外、取りに行けなかった回数、起こされるまでの遅れ（時計のずれで負になるものを含む）、定期取得の回数、メッセージごとの
 * 先着の経路、定期取得で届いたものの遅れ、UnifiedPush の経路の記録の除外を確かめる。
 */
class DeliveryStatsTest {

    private val now = 30 * DAY

    /** ntfy が元メッセージを受け付けた時刻（UNIX 秒）。既定で、受け口が起こされた時刻の 1 秒前にする。 */
    private fun wake(
        at: Long,
        source: WakeSource = WakeSource.FCM,
        result: WakeResult = WakeResult.FETCHED,
        priority: FcmPriority? = FcmPriority.HIGH,
        originalPriority: FcmPriority? = FcmPriority.HIGH,
        messageEpochSeconds: Long? = at / 1000 - 1,
    ) = FcmWakeRecord(
        receivedAtEpochMillis = at,
        source = source,
        result = result,
        messageEpochSeconds = messageEpochSeconds,
        priority = priority,
        originalPriority = originalPriority,
    )

    /** payload の送った時刻は、既定で受信処理へ渡した時刻の 100 ミリ秒前。[sentMillisAgo] が null なら送った時刻を持たない。 */
    private fun message(
        at: Long,
        route: DeliveryRoute,
        outcome: DeliveryOutcome,
        id: String? = "p1",
        revision: Int? = null,
        sentMillisAgo: Long? = 100,
    ) = ReceivedMessageRecord(
        receivedAtEpochMillis = at,
        route = route,
        outcome = outcome,
        payloadId = id,
        revision = revision,
        typeName = id?.let { "NotificationPayload" },
        sentAtEpochMillis = id?.let { sentMillisAgo?.let { ago -> at - ago } },
    )

    private fun stats(records: List<DeliveryRecord>, period: DeliveryStatsPeriod): DeliveryStats =
        deliveryStats(records, now).single { it.period == period }

    private fun day(records: List<DeliveryRecord>) = stats(records, DeliveryStatsPeriod.LAST_24_HOURS)

    private fun week(records: List<DeliveryRecord>) = stats(records, DeliveryStatsPeriod.LAST_7_DAYS)

    /** 先着の経路ごとの件数。 */
    private fun arrivedCounts(stats: DeliveryStats) =
        Triple(stats.arrivedByFcm, stats.arrivedByRetry, stats.arrivedByPeriodic)

    /** 記録が無ければ、両方の期間とも数はすべて 0 で、遅れは無く、数えるものが無いとされる。 */
    @Test
    fun emptyRecordsYieldNothingInBothPeriods() {
        val all = deliveryStats(emptyList(), now)

        assertEquals(DeliveryStatsPeriod.entries, all.map { it.period })
        all.forEach { stats ->
            assertEquals(
                DeliveryStats(
                    period = stats.period,
                    fcmWakes = 0,
                    highPriorityWakes = 0,
                    downgradedWakes = 0,
                    failedWakes = 0,
                    wakeDelay = null,
                    periodicRuns = 0,
                    failedPeriodicRuns = 0,
                    arrivedByFcm = 0,
                    arrivedByRetry = 0,
                    arrivedByPeriodic = 0,
                    periodicArrivalDelay = null,
                ),
                stats,
            )
            assertFalse(stats.hasRecords)
        }
    }

    /** 期間の始まりちょうどの記録は数え、その 1 ミリ秒前の記録は数えない。24 時間と 7 日のそれぞれで同じ。 */
    @Test
    fun periodStartIsInclusive() {
        val records = listOf(
            wake(now - DAY),
            wake(now - DAY - 1),
            wake(now - 7 * DAY),
            wake(now - 7 * DAY - 1),
        )

        assertEquals(1, day(records).fcmWakes)
        assertEquals(3, week(records).fcmWakes)
    }

    /** 定期取得の回数も、取りに行き始めた時刻が期間の始まりちょうどなら数え、1 ミリ秒前なら数えない。 */
    @Test
    fun periodicRunsFollowPeriodStart() {
        val records = listOf(
            wake(now - DAY, source = WakeSource.PERIODIC),
            wake(now - DAY - 1, source = WakeSource.PERIODIC),
            wake(now - 7 * DAY, source = WakeSource.PERIODIC),
            wake(now - 7 * DAY - 1, source = WakeSource.PERIODIC),
        )

        assertEquals(1, day(records).periodicRuns)
        assertEquals(3, week(records).periodicRuns)
    }

    /** 端末の時計が戻って今より後の時刻を持つ記録も、直近のものとして数える。 */
    @Test
    fun recordsAfterNowAreCounted() {
        val records = listOf(wake(now + HOUR))

        assertEquals(1, day(records).fcmWakes)
        assertEquals(1, week(records).fcmWakes)
    }

    /**
     * high で送られた回は、送られたときの優先度が high の回を数える。引き下げは、そのうち届いたときが normal の回だけを
     * 数える。
     */
    @Test
    fun highPriorityAndDowngradeCounts() {
        data class Case(val original: FcmPriority?, val delivered: FcmPriority?, val high: Int, val downgraded: Int)
        listOf(
            Case(FcmPriority.HIGH, FcmPriority.NORMAL, high = 1, downgraded = 1),
            Case(FcmPriority.HIGH, FcmPriority.HIGH, high = 1, downgraded = 0),
            Case(FcmPriority.HIGH, FcmPriority.UNKNOWN, high = 1, downgraded = 0),
            Case(FcmPriority.NORMAL, FcmPriority.NORMAL, high = 0, downgraded = 0),
            Case(FcmPriority.UNKNOWN, FcmPriority.NORMAL, high = 0, downgraded = 0),
            Case(null, null, high = 0, downgraded = 0),
        ).forEach { case ->
            val stats = day(listOf(wake(now - HOUR, priority = case.delivered, originalPriority = case.original)))

            assertEquals(case.high, stats.highPriorityWakes, "case=$case")
            assertEquals(case.downgraded, stats.downgradedWakes, "case=$case")
            assertEquals(1, stats.fcmWakes, "case=$case")
        }
    }

    /** debug ビルド限定の受け口から起こした回は、回数・引き下げ・取りに行けなかった回数・遅れ・定期取得の回数のどれにも数えない。 */
    @Test
    fun debugPollWakesAreExcluded() {
        val records = listOf(
            wake(
                now - HOUR,
                source = WakeSource.DEBUG_POLL,
                result = WakeResult.FETCH_FAILED,
                priority = FcmPriority.NORMAL,
            ),
        )

        val stats = day(records)

        assertEquals(0, stats.fcmWakes)
        assertEquals(0, stats.highPriorityWakes)
        assertEquals(0, stats.downgradedWakes)
        assertEquals(0, stats.failedWakes)
        assertNull(stats.wakeDelay)
        assertEquals(0, stats.periodicRuns)
        assertEquals(0, stats.failedPeriodicRuns)
        assertFalse(stats.hasRecords)
    }

    /**
     * debug ビルド限定の受け口から起こした回に取りに行ったメッセージは、FCM の経路の受信処理として記録されるため、
     * 起こされた回数には入らないまま、FCM で起こされて届いたものに数える。
     */
    @Test
    fun messagesFetchedOnDebugPollCountAsFcmArrivals() {
        val at = now - HOUR
        val records = listOf(
            wake(at, source = WakeSource.DEBUG_POLL),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED),
        )

        val stats = day(records)

        assertEquals(0, stats.fcmWakes)
        assertEquals(Triple(1, 0, 0), arrivedCounts(stats))
    }

    /** 定期取得の回は、FCM に起こされた回数・引き下げ・取りに行けなかった回数・遅れのどれにも数えない。 */
    @Test
    fun periodicWakesAreExcludedFromFcmWakes() {
        val records = listOf(wake(now - HOUR, source = WakeSource.PERIODIC, result = WakeResult.FETCH_FAILED))

        val stats = day(records)

        assertEquals(0, stats.fcmWakes)
        assertEquals(0, stats.highPriorityWakes)
        assertEquals(0, stats.failedWakes)
        assertNull(stats.wakeDelay)
    }

    /** 定期取得の回数は、定期取得の回だけを数え、FCM で起こされた回と debug ビルド限定の受け口の回は数えない。 */
    @Test
    fun periodicRunsCountOnlyPeriodicWakes() {
        val at = now - HOUR
        val records = listOf(
            wake(at, source = WakeSource.PERIODIC),
            wake(at, source = WakeSource.PERIODIC),
            wake(at, source = WakeSource.FCM),
            wake(at, source = WakeSource.DEBUG_POLL),
        )

        val stats = day(records)

        assertEquals(2, stats.periodicRuns)
        assertEquals(0, stats.failedPeriodicRuns)
        assertEquals(1, stats.fcmWakes)
        assertTrue(stats.hasRecords)
    }

    /** 定期取得で取りに行けなかった回数は、FCM で起こされた回の失敗と同じ結果（取得の失敗・カーソルを読めない・想定外の例外）を数える。 */
    @Test
    fun failedPeriodicRunsUseSameResultsAsFailedWakes() {
        val failed = setOf(WakeResult.FETCH_FAILED, WakeResult.CURSOR_UNAVAILABLE, WakeResult.FAILED)
        WakeResult.entries.forEach { result ->
            val periodic = day(listOf(wake(now - HOUR, source = WakeSource.PERIODIC, result = result)))
            val fcm = day(listOf(wake(now - HOUR, source = WakeSource.FCM, result = result)))
            val expected = if (result in failed) 1 else 0

            assertEquals(1, periodic.periodicRuns, "result=$result")
            assertEquals(expected, periodic.failedPeriodicRuns, "result=$result")
            assertEquals(0, periodic.failedWakes, "result=$result")
            assertEquals(expected, fcm.failedWakes, "result=$result")
            assertEquals(0, fcm.failedPeriodicRuns, "result=$result")
        }
    }

    /** 取りに行けなかった回数は、取得の失敗・カーソルを読めない・想定外の例外を数え、ほかの結果は数えない。 */
    @Test
    fun failedWakesCountResultsThatNeedRetry() {
        val failed = setOf(WakeResult.FETCH_FAILED, WakeResult.CURSOR_UNAVAILABLE, WakeResult.FAILED)
        WakeResult.entries.forEach { result ->
            val records = listOf(wake(now - HOUR, result = result))

            assertEquals(if (result in failed) 1 else 0, day(records).failedWakes, "result=$result")
        }
    }

    /** 起こされるまでの遅れは、受け口が起こされた時刻から元メッセージの時刻を引いたものの中央値と最大値。件数が奇数。 */
    @Test
    fun wakeDelayMedianAndMaxWithOddCount() {
        val at = now - HOUR
        val records = listOf(1L, 3L, 2L).map { seconds -> wake(at, messageEpochSeconds = at / 1000 - seconds) }

        assertEquals(MillisSpread(medianMillis = 2_000, maxMillis = 3_000), day(records).wakeDelay)
    }

    /** 件数が偶数なら、中央の 2 つの平均を中央値とする。 */
    @Test
    fun wakeDelayMedianWithEvenCount() {
        val at = now - HOUR
        val records = listOf(1L, 2L, 4L, 10L).map { seconds -> wake(at, messageEpochSeconds = at / 1000 - seconds) }

        assertEquals(MillisSpread(medianMillis = 3_000, maxMillis = 10_000), day(records).wakeDelay)
    }

    /** 端末の時計がサーバより遅れていると遅れは負になり、そのまま集計する。 */
    @Test
    fun wakeDelayCanBeNegativeWithClockSkew() {
        val at = now - HOUR
        val records = listOf(
            wake(at, messageEpochSeconds = at / 1000 + 3),
            wake(at, messageEpochSeconds = at / 1000 + 1),
            wake(at, messageEpochSeconds = at / 1000 + 2),
        )

        assertEquals(MillisSpread(medianMillis = -2_000, maxMillis = -1_000), day(records).wakeDelay)
    }

    /** 元メッセージの時刻が無い（0 以下を含む）回は遅れに数えない。1 回も無ければ遅れは無い。 */
    @Test
    fun wakeDelaySkipsMissingMessageTime() {
        val at = now - HOUR
        val missing = listOf(wake(at, messageEpochSeconds = null), wake(at, messageEpochSeconds = 0))

        assertNull(day(missing).wakeDelay)
        assertEquals(2, day(missing).fcmWakes)
        assertEquals(
            MillisSpread(medianMillis = 5_000, maxMillis = 5_000),
            day(missing + wake(at, messageEpochSeconds = at / 1000 - 5)).wakeDelay,
        )
    }

    /** 経路ごとに別の payload が届けば、それぞれの先着の経路の件数に数える。 */
    @Test
    fun arrivalsAreCountedPerFirstRoute() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "f1"),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "f2"),
            message(at, DeliveryRoute.RETRY, DeliveryOutcome.PROCESSED, id = "r1"),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "p1"),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "p2"),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "p3"),
        )

        val stats = day(records)

        assertEquals(Triple(2, 1, 3), arrivedCounts(stats))
        assertTrue(stats.hasRecords)
    }

    /** FCM と定期取得の両方で届いたメッセージは、新規に処理した側の経路で 1 件だけ数える。 */
    @Test
    fun messageReachedByFcmAndPeriodicCountsOnceByProcessedRoute() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "a"),
            message(at + 1_000, DeliveryRoute.PERIODIC, DeliveryOutcome.DUPLICATE, id = "a"),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "b"),
            message(at + 1_000, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE, id = "b"),
        )

        assertEquals(Triple(1, 0, 1), arrivedCounts(day(records)))
    }

    /** やり直しの仕事だけで届いたメッセージは、やり直しで届いたものに数える。 */
    @Test
    fun messageReachedOnlyByRetryCountsAsRetry() {
        val records = listOf(message(now - HOUR, DeliveryRoute.RETRY, DeliveryOutcome.PROCESSED))

        assertEquals(Triple(0, 1, 0), arrivedCounts(day(records)))
    }

    /** 重複と記録された側が時刻では先でも、先着は新規に処理した側とする。時計が戻って後着の時刻が早くても同じ。 */
    @Test
    fun processedRecordIsFirstEvenIfDuplicateIsEarlier() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE),
            message(at + 5_000, DeliveryRoute.RETRY, DeliveryOutcome.PROCESSED),
        )

        assertEquals(Triple(0, 1, 0), arrivedCounts(day(records)))
    }

    /** 新規に処理した記録が複数あれば、そのうち最も早いものを先着とする。 */
    @Test
    fun earliestProcessedRecordIsFirst() {
        val at = now - HOUR
        val records = listOf(
            message(at + 2_000, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED),
        )

        assertEquals(Triple(0, 0, 1), arrivedCounts(day(records)))
    }

    /** 新規に処理した記録が無い（どちらも自分宛てでない等）ときは、最も早く渡した記録を先着とする。 */
    @Test
    fun earliestRecordIsFirstWithoutProcessedOne() {
        val at = now - HOUR
        val records = listOf(
            message(at + 2_000, DeliveryRoute.FCM, DeliveryOutcome.NOT_FOR_ME),
            message(at, DeliveryRoute.RETRY, DeliveryOutcome.NOT_FOR_ME),
        )

        assertEquals(Triple(0, 1, 0), arrivedCounts(day(records)))
    }

    /** 同じ経路で 2 回届いたメッセージは、1 件として数える。 */
    @Test
    fun repeatedArrivalOnOneRouteIsCountedOnce() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED),
            message(at + 1_000, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE),
        )

        assertEquals(Triple(1, 0, 0), arrivedCounts(day(records)))
    }

    /** id が同じでも改版が違えば別のメッセージとして数える。 */
    @Test
    fun revisionsAreCountedSeparately() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, revision = 1),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, revision = 2),
        )

        assertEquals(Triple(1, 0, 1), arrivedCounts(day(records)))
    }

    /** 復号に至らなかった記録は payload が無くまとめられないため、数えない。 */
    @Test
    fun recordsWithoutPayloadAreNotCounted() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.INTERCEPTED, id = null),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.UNREADABLE, id = null),
        )

        val stats = day(records)

        assertEquals(Triple(0, 0, 0), arrivedCounts(stats))
        assertFalse(stats.hasRecords)
    }

    /** UnifiedPush の経路の記録だけなら、何も数えない。 */
    @Test
    fun unifiedPushOnlyRecordsAreDropped() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "u1"),
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "u2"),
        )

        val stats = day(records)

        assertEquals(Triple(0, 0, 0), arrivedCounts(stats))
        assertNull(stats.periodicArrivalDelay)
        assertFalse(stats.hasRecords)
    }

    /**
     * UnifiedPush の経路の記録は、まとめる前に捨てる。UnifiedPush が新規に処理した先着でも、同じ payload の FCM 側の
     * 記録を先着として数える。
     */
    @Test
    fun unifiedPushRecordNeverWinsFirstArrival() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "a"),
            message(at + 1_000, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE, id = "a"),
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "b"),
            message(at + 2_000, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "b"),
        )

        assertEquals(Triple(1, 0, 1), arrivedCounts(day(records)))
    }

    /** 先着が定期取得だったものについて、受信処理へ渡した時刻から送った時刻を引いた遅れの中央値と最大値を出す。 */
    @Test
    fun periodicArrivalDelayMedianAndMax() {
        val at = now - HOUR
        val records = listOf(1_000L, 9_000L, 3_000L).mapIndexed { index, delay ->
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "p$index", sentMillisAgo = delay)
        }

        assertEquals(MillisSpread(medianMillis = 3_000, maxMillis = 9_000), day(records).periodicArrivalDelay)
    }

    /** 定期取得の遅れは、送った時刻が無いものと、先着が定期取得でないものを数えない。 */
    @Test
    fun periodicArrivalDelaySkipsMissingSentTimeAndOtherRoutes() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "p1", sentMillisAgo = null),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "p2", sentMillisAgo = 4_000),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "f1", sentMillisAgo = 50_000),
            message(at, DeliveryRoute.RETRY, DeliveryOutcome.PROCESSED, id = "r1", sentMillisAgo = 60_000),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "x1", sentMillisAgo = 70_000),
            message(at + 1_000, DeliveryRoute.PERIODIC, DeliveryOutcome.DUPLICATE, id = "x1", sentMillisAgo = 71_000),
        )

        val stats = day(records)

        assertEquals(2, stats.arrivedByPeriodic)
        assertEquals(MillisSpread(medianMillis = 4_000, maxMillis = 4_000), stats.periodicArrivalDelay)
    }

    /** 送った時刻が無いものしか無ければ、定期取得で届いたものの遅れは無い。件数には数える。 */
    @Test
    fun periodicArrivalDelayIsNullWithoutSentTimes() {
        val records = listOf(
            message(now - HOUR, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, sentMillisAgo = null),
        )

        val stats = day(records)

        assertEquals(1, stats.arrivedByPeriodic)
        assertNull(stats.periodicArrivalDelay)
    }

    /** 送信端末の時計が受信端末より進んでいると遅れは負になり、そのまま集計する。 */
    @Test
    fun periodicArrivalDelayCanBeNegative() {
        val records = listOf(
            message(now - HOUR, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, sentMillisAgo = -2_000),
        )

        assertEquals(MillisSpread(medianMillis = -2_000, maxMillis = -2_000), day(records).periodicArrivalDelay)
    }

    /**
     * メッセージを期間に入れるかは先着の時刻で決める。先着が期間の前にあれば、期間内に届いた後着の記録があっても
     * その期間には数えない。
     */
    @Test
    fun arrivalBelongsToPeriodOfFirstRecord() {
        val records = listOf(
            message(now - DAY - 10, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED),
            message(now - DAY + 10, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE),
        )

        val day = day(records)
        val week = week(records)

        assertEquals(Triple(0, 0, 0), arrivedCounts(day))
        assertFalse(day.hasRecords)
        assertEquals(Triple(0, 0, 1), arrivedCounts(week))
    }

    /** 期間の始まりちょうどの先着は数え、その 1 ミリ秒前の先着は数えない。 */
    @Test
    fun arrivalPeriodStartIsInclusive() {
        val records = listOf(
            message(now - DAY, DeliveryRoute.RETRY, DeliveryOutcome.PROCESSED, id = "a"),
            message(now - DAY - 1, DeliveryRoute.RETRY, DeliveryOutcome.PROCESSED, id = "b"),
        )

        assertEquals(Triple(0, 1, 0), arrivedCounts(day(records)))
        assertEquals(Triple(0, 2, 0), arrivedCounts(week(records)))
    }
}
