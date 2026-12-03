package to.sava.peranta.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import to.sava.peranta.platform.RecordingLogWriter
import to.sava.peranta.platform.recordingLogger
import to.sava.peranta.receive.DeliveryStats
import to.sava.peranta.receive.DeliveryStatsPeriod
import to.sava.peranta.receive.MillisSpread
import to.sava.peranta.receive.deliveryStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 受信経路の計測の集計を、動作チェックの計測の表示（[deliveryStatsReport]・[deliveryReport]、§10.5）にする整形と、
 * 記録を読めなかったときの扱いを検証する。
 */
class DeliveryStatsReportTest {

    private fun stats(
        period: DeliveryStatsPeriod = DeliveryStatsPeriod.LAST_24_HOURS,
        fcmWakes: Int = 12,
        highPriorityWakes: Int = 10,
        downgradedWakes: Int = 2,
        failedWakes: Int = 1,
        wakeDelay: MillisSpread? = MillisSpread(medianMillis = 1_234, maxMillis = 35_000),
        fcmOnly: Int = 1,
        unifiedPushOnly: Int = 0,
        bothRoutes: Int = 10,
        fcmFirst: Int = 3,
        fcmLateLag: MillisSpread? = MillisSpread(medianMillis = 800, maxMillis = 5_000),
        unifiedPushLateLag: MillisSpread? = MillisSpread(medianMillis = 300, maxMillis = 1_000),
    ) = DeliveryStats(
        period = period,
        fcmWakes = fcmWakes,
        highPriorityWakes = highPriorityWakes,
        downgradedWakes = downgradedWakes,
        failedWakes = failedWakes,
        wakeDelay = wakeDelay,
        fcmOnly = fcmOnly,
        unifiedPushOnly = unifiedPushOnly,
        bothRoutes = bothRoutes,
        fcmFirst = fcmFirst,
        fcmLateLag = fcmLateLag,
        unifiedPushLateLag = unifiedPushLateLag,
    )

    /** 数えるものが何も無い期間の集計。 */
    private val emptyStats = stats(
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
    )

    /** 表示は期間ごとの見出しを持つ区切りを並べ、読み方の注意に時計のずれを含む旨を添える。 */
    @Test
    fun reportHasPeriodSectionsAndClockSkewNote() {
        val report = deliveryStatsReport(
            listOf(stats(period = DeliveryStatsPeriod.LAST_24_HOURS), stats(period = DeliveryStatsPeriod.LAST_7_DAYS)),
        )

        assertEquals(DELIVERY_REPORT_ID, report.id)
        assertEquals("受信経路の計測", report.title)
        assertEquals(listOf("直近 24 時間", "直近 7 日"), report.sections.map { it.heading })
        assertTrue(report.note.orEmpty().contains("時計のずれ"), "note=${report.note}")
    }

    /**
     * 集計の各値を、回数（high で送られたうちの引き下げ）・遅れ・届き方・両方で届いたもの・後だった経路ごとの差の
     * 順の行にする。
     */
    @Test
    fun linesShowEveryFigure() {
        assertEquals(
            listOf(
                "FCM で起こされた回数: 12 回（high で送られた 10 回のうち normal へ引き下げ 2 回、取りに行けなかった 1 回）",
                "起こされるまでの遅れ: 中央値 1.2 秒、最大 35.0 秒",
                "メッセージの届き方: 両方 10 件、FCM だけ 1 件、UnifiedPush だけ 0 件",
                "両方で届いたもの: FCM が先 3 件、UnifiedPush が先 7 件",
                "FCM が後だった件の差: 中央値 0.8 秒、最大 5.0 秒",
                "UnifiedPush が後だった件の差: 中央値 0.3 秒、最大 1.0 秒",
            ),
            deliveryStatsLines(stats()),
        )
    }

    /** 遅れを測れた回が無ければ遅れの行を、両方で届いたものが無ければその件数と差の行を出さない。 */
    @Test
    fun linesOmitDelayAndLagWhenAbsent() {
        assertEquals(
            listOf(
                "FCM で起こされた回数: 0 回（high で送られた 0 回のうち normal へ引き下げ 0 回、取りに行けなかった 0 回）",
                "メッセージの届き方: 両方 0 件、FCM だけ 0 件、UnifiedPush だけ 2 件",
            ),
            deliveryStatsLines(emptyStats.copy(unifiedPushOnly = 2)),
        )
    }

    /** 後だった経路の片方にしか差が無ければ、その経路の行だけを出す。 */
    @Test
    fun linesShowOnlyLagsThatExist() {
        val lines = deliveryStatsLines(stats(fcmFirst = 0, unifiedPushLateLag = null))

        assertTrue("両方で届いたもの: FCM が先 0 件、UnifiedPush が先 10 件" in lines, "$lines")
        assertTrue(lines.any { it.startsWith("FCM が後だった件の差") }, "$lines")
        assertTrue(lines.none { it.startsWith("UnifiedPush が後だった件の差") }, "$lines")
    }

    /** 数えるものが無い期間は、記録が無い旨の 1 行にする。 */
    @Test
    fun emptyPeriodShowsNoRecordsLine() {
        assertEquals(listOf("この期間の記録はありません。"), deliveryStatsLines(emptyStats))
    }

    /** 記録を読めたときは、読んだ記録を集計した表示に、状態の区切りを先に並べて返す。 */
    @Test
    fun deliveryReportAggregatesLoadedRecords() = runTest {
        val status = HealthReportSection(heading = "FCM の購読", lines = listOf("購読の記録: なし"))
        val now = 10 * 24 * 60 * 60 * 1000L
        var loadedAt: Long? = null

        val report = deliveryReport(now, listOf(status), loadRecords = { at -> loadedAt = at; emptyList() })

        assertEquals(now, loadedAt)
        assertEquals(deliveryStatsReport(deliveryStats(emptyList(), now), listOf(status)), report)
    }

    /** 記録を読めなかったときは、ログに残し、状態の区切りに読めなかった旨を添えた表示を返す。 */
    @Test
    fun deliveryReportFallsBackWhenRecordsAreUnreadable() = runTest {
        val status = HealthReportSection(heading = "FCM の購読", lines = listOf("購読の記録: なし"))
        val writer = RecordingLogWriter()

        val report = deliveryReport(
            now = 0,
            statusSections = listOf(status),
            loadRecords = { throw IllegalStateException("unreadable") },
            log = recordingLogger(writer, "DeliveryReport"),
        )

        assertEquals(deliveryRecordsUnreadableReport(listOf(status)), report)
        assertTrue(writer.recorded.any { it.contains("failed to load delivery records") }, "${writer.recorded}")
    }

    /** 読み込みの取り消しは、読めなかった扱いにせずそのまま伝える。 */
    @Test
    fun deliveryReportPropagatesCancellation() = runTest {
        assertFailsWith<CancellationException> {
            deliveryReport(now = 0, statusSections = emptyList(), loadRecords = { throw CancellationException("cancelled") })
        }
    }

    /** 状態の区切り（FCM の購読など）は、期間ごとの集計の前に並べる。 */
    @Test
    fun statusSectionsComeBeforePeriods() {
        val status = HealthReportSection(heading = "FCM の購読", lines = listOf("購読の記録: なし"))

        val report = deliveryStatsReport(
            stats = listOf(stats(period = DeliveryStatsPeriod.LAST_24_HOURS), stats(period = DeliveryStatsPeriod.LAST_7_DAYS)),
            statusSections = listOf(status),
        )

        assertEquals(listOf("FCM の購読", "直近 24 時間", "直近 7 日"), report.sections.map { it.heading })
        assertEquals(status, report.sections.first())
    }

    /** 記録を読めなかったときは、読めなかった旨を注意に出し、状態の区切りだけを並べて期間の区切りは持たない。 */
    @Test
    fun unreadableReportKeepsOnlyStatusSections() {
        val status = HealthReportSection(heading = "FCM の購読", lines = listOf("購読の記録: なし"))

        val report = deliveryRecordsUnreadableReport(statusSections = listOf(status))

        assertEquals(DELIVERY_REPORT_ID, report.id)
        assertEquals("メッセージの届き方の記録を読めませんでした。", report.note)
        assertEquals(listOf(status), report.sections)
    }

    /**
     * 時間の長さは、1 分未満を 0.1 秒単位、1 時間未満を分と秒、それ以上を時間と分で四捨五入して表し、負の値には
     * 「-」を付ける。丸めて 0 になる負の値には付けない。
     */
    @Test
    fun durationsAreFormattedByMagnitude() {
        listOf(
            0L to "0.0 秒",
            1_234L to "1.2 秒",
            1_250L to "1.3 秒",
            59_949L to "59.9 秒",
            59_950L to "1 分 0 秒",
            65_000L to "1 分 5 秒",
            3_599_499L to "59 分 59 秒",
            3_599_500L to "1 時間 0 分",
            7_530_000L to "2 時間 6 分",
            -1_234L to "-1.2 秒",
            -65_000L to "-1 分 5 秒",
            -30L to "0.0 秒",
        ).forEach { (millis, expected) -> assertEquals(expected, formatDurationMillis(millis), "millis=$millis") }
    }
}
