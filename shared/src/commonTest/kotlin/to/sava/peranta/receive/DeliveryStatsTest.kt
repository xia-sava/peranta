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
 * 除外、取りに行けなかった回数、起こされるまでの遅れ（時計のずれで負になるものを含む）、メッセージごとの経路の比較を
 * 確かめる。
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

    private fun message(
        at: Long,
        route: DeliveryRoute,
        outcome: DeliveryOutcome,
        id: String? = "p1",
        revision: Int? = null,
    ) = ReceivedMessageRecord(
        receivedAtEpochMillis = at,
        route = route,
        outcome = outcome,
        payloadId = id,
        revision = revision,
        typeName = id?.let { "NotificationPayload" },
        sentAtEpochMillis = id?.let { at - 100 },
    )

    private fun stats(records: List<DeliveryRecord>, period: DeliveryStatsPeriod): DeliveryStats =
        deliveryStats(records, now).single { it.period == period }

    private fun day(records: List<DeliveryRecord>) = stats(records, DeliveryStatsPeriod.LAST_24_HOURS)

    private fun week(records: List<DeliveryRecord>) = stats(records, DeliveryStatsPeriod.LAST_7_DAYS)

    /** 記録が無ければ、両方の期間とも数はすべて 0 で、遅れと差は無く、数えるものが無いとされる。 */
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
                    fcmOnly = 0,
                    unifiedPushOnly = 0,
                    bothRoutes = 0,
                    fcmFirst = 0,
                    fcmLateLag = null,
                    unifiedPushLateLag = null,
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

    /** debug ビルド限定の受け口から起こした回は、回数・引き下げ・取りに行けなかった回数・遅れのどれにも数えない。 */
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
        assertFalse(stats.hasRecords)
    }

    /**
     * debug ビルド限定の受け口から起こした回に取りに行ったメッセージは、FCM の経路の受信処理として記録されるため、
     * 起こされた回数には入らないまま、経路の比較には FCM の経路として数える。
     */
    @Test
    fun messagesFetchedOnDebugPollCountAsFcmRoute() {
        val at = now - HOUR
        val records = listOf(
            wake(at, source = WakeSource.DEBUG_POLL),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED),
        )

        val stats = day(records)

        assertEquals(0, stats.fcmWakes)
        assertEquals(1, stats.fcmOnly)
    }

    /**
     * やり直しの仕事と定期取得で取りに行ったメッセージは、経路の比較で FCM の経路として数える。FCM で起こされた取得と
     * 重なっても両方の経路で届いたとはせず、UnifiedPush と重なれば FCM の経路が後だったものとして差を出す。
     */
    @Test
    fun retryAndPeriodicArrivalsCountAsFcmRoute() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.RETRY, DeliveryOutcome.PROCESSED, id = "r1"),
            message(at, DeliveryRoute.PERIODIC, DeliveryOutcome.PROCESSED, id = "p1"),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "f1"),
            message(at + 1_000, DeliveryRoute.RETRY, DeliveryOutcome.DUPLICATE, id = "f1"),
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "u1"),
            message(at + 2_000, DeliveryRoute.PERIODIC, DeliveryOutcome.DUPLICATE, id = "u1"),
        )

        val stats = day(records)

        assertEquals(3, stats.fcmOnly)
        assertEquals(0, stats.unifiedPushOnly)
        assertEquals(1, stats.bothRoutes)
        assertEquals(0, stats.fcmFirst)
        assertEquals(MillisSpread(medianMillis = 2_000, maxMillis = 2_000), stats.fcmLateLag)
        assertNull(stats.unifiedPushLateLag)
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

    /** 片方の経路だけで届いたメッセージは、その経路だけの数に入り、両方の数にも差にも入らない。 */
    @Test
    fun singleRouteArrivalsAreCountedPerRoute() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "f1"),
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "u1"),
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "u2"),
        )

        val stats = day(records)

        assertEquals(1, stats.fcmOnly)
        assertEquals(2, stats.unifiedPushOnly)
        assertEquals(0, stats.bothRoutes)
        assertNull(stats.fcmLateLag)
        assertNull(stats.unifiedPushLateLag)
        assertTrue(stats.hasRecords)
    }

    /**
     * 両方の経路で届いたメッセージは、新規に処理した側を先着とし、FCM が先だった数を出す。先着からもう一方の経路で
     * 届くまでの差は、後だった経路（FCM が後・UnifiedPush が後）に分けて中央値と最大値を出す。
     */
    @Test
    fun bothRoutesSplitLagByLaterRoute() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "a"),
            message(at + 1_000, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE, id = "a"),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, id = "b"),
            message(at + 3_000, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.DUPLICATE, id = "b"),
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, id = "c"),
            message(at + 8_000, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE, id = "c"),
        )

        val stats = day(records)

        assertEquals(3, stats.bothRoutes)
        assertEquals(1, stats.fcmFirst)
        assertEquals(MillisSpread(medianMillis = 4_500, maxMillis = 8_000), stats.fcmLateLag)
        assertEquals(MillisSpread(medianMillis = 3_000, maxMillis = 3_000), stats.unifiedPushLateLag)
        assertEquals(0, stats.fcmOnly)
        assertEquals(0, stats.unifiedPushOnly)
    }

    /** 先着は時刻ではなく新規に処理した側で決める。時計が戻って後着の時刻が早くても、差は負のまま集計する。 */
    @Test
    fun processedRecordIsFirstEvenIfLaterInTime() {
        val at = now - HOUR
        val records = listOf(
            message(at + 5_000, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE),
        )

        val stats = day(records)

        assertEquals(1, stats.bothRoutes)
        assertEquals(0, stats.fcmFirst)
        assertEquals(MillisSpread(medianMillis = -5_000, maxMillis = -5_000), stats.fcmLateLag)
        assertNull(stats.unifiedPushLateLag)
    }

    /** 新規に処理した記録が無い（どちらも自分宛てでない等）ときは、最も早く渡した記録を先着とする。 */
    @Test
    fun earliestRecordIsFirstWithoutProcessedOne() {
        val at = now - HOUR
        val records = listOf(
            message(at + 2_000, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.NOT_FOR_ME),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.NOT_FOR_ME),
        )

        val stats = day(records)

        assertEquals(1, stats.bothRoutes)
        assertEquals(1, stats.fcmFirst)
        assertEquals(MillisSpread(medianMillis = 2_000, maxMillis = 2_000), stats.unifiedPushLateLag)
    }

    /** 差は、先着からもう一方の経路で最初に届いた記録までで測る。 */
    @Test
    fun lagUsesEarliestRecordOfTheOtherRoute() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED),
            message(at + 9_000, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.DUPLICATE),
            message(at + 4_000, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.DUPLICATE),
        )

        assertEquals(MillisSpread(medianMillis = 4_000, maxMillis = 4_000), day(records).unifiedPushLateLag)
    }

    /** 同じ経路で 2 回届いたメッセージは、その経路だけで届いたものとする。 */
    @Test
    fun repeatedArrivalOnOneRouteIsSingleRoute() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED),
            message(at + 1_000, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE),
        )

        val stats = day(records)

        assertEquals(1, stats.fcmOnly)
        assertEquals(0, stats.bothRoutes)
    }

    /** id が同じでも改版が違えば別のメッセージとして比べる。 */
    @Test
    fun revisionsAreComparedSeparately() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED, revision = 1),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.PROCESSED, revision = 2),
        )

        val stats = day(records)

        assertEquals(1, stats.fcmOnly)
        assertEquals(1, stats.unifiedPushOnly)
        assertEquals(0, stats.bothRoutes)
    }

    /** 復号に至らなかった記録は比べられないため、経路の比較に数えない。 */
    @Test
    fun recordsWithoutPayloadAreNotCompared() {
        val at = now - HOUR
        val records = listOf(
            message(at, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.INTERCEPTED, id = null),
            message(at, DeliveryRoute.FCM, DeliveryOutcome.UNREADABLE, id = null),
        )

        val stats = day(records)

        assertEquals(0, stats.fcmOnly + stats.unifiedPushOnly + stats.bothRoutes)
        assertFalse(stats.hasRecords)
    }

    /**
     * メッセージを期間に入れるかは先着の時刻で決める。先着が期間の前にあれば、期間内に届いた後着だけを片方の経路の
     * 到着として数えない。
     */
    @Test
    fun arrivalBelongsToPeriodOfFirstRecord() {
        val records = listOf(
            message(now - DAY - 10, DeliveryRoute.UNIFIED_PUSH, DeliveryOutcome.PROCESSED),
            message(now - DAY + 10, DeliveryRoute.FCM, DeliveryOutcome.DUPLICATE),
        )

        val day = day(records)
        val week = week(records)

        assertEquals(0, day.fcmOnly + day.unifiedPushOnly + day.bothRoutes)
        assertEquals(1, week.bothRoutes)
        assertEquals(MillisSpread(medianMillis = 20, maxMillis = 20), week.fcmLateLag)
    }
}
