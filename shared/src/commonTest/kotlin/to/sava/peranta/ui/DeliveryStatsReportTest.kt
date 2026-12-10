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
        periodicRuns: Int = 96,
        failedPeriodicRuns: Int = 3,
        arrivedByFcm: Int = 40,
        arrivedByRetry: Int = 2,
        arrivedByPeriodic: Int = 5,
        periodicArrivalDelay: MillisSpread? = MillisSpread(medianMillis = 421_000, maxMillis = 3_725_000),
    ) = DeliveryStats(
        period = period,
        fcmWakes = fcmWakes,
        highPriorityWakes = highPriorityWakes,
        downgradedWakes = downgradedWakes,
        failedWakes = failedWakes,
        wakeDelay = wakeDelay,
        periodicRuns = periodicRuns,
        failedPeriodicRuns = failedPeriodicRuns,
        arrivedByFcm = arrivedByFcm,
        arrivedByRetry = arrivedByRetry,
        arrivedByPeriodic = arrivedByPeriodic,
        periodicArrivalDelay = periodicArrivalDelay,
    )

    /** 数えるものが何も無い期間の集計。 */
    private val emptyStats = stats(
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

    /** 読み方の注意は、UnifiedPush（ntfy アプリ）に触れない。 */
    @Test
    fun noteDoesNotMentionUnifiedPush() {
        val report = deliveryStatsReport(listOf(stats()))

        assertTrue(!report.note.orEmpty().contains("UnifiedPush"), "note=${report.note}")
    }

    /**
     * 集計の各値を、FCM で起こされた回数（high で送られたうちの引き下げ・取りに行けなかった回数）・起こされるまでの
     * 遅れ・定期取得の回数・メッセージの届き方・定期取得で届いたものの遅れの順の行にする。
     */
    @Test
    fun linesShowEveryFigure() {
        assertEquals(
            listOf(
                "FCM で起こされた回数: 12 回（high で送られた 10 回のうち normal へ引き下げ 2 回、取りに行けなかった 1 回）",
                "起こされるまでの遅れ: 中央値 1.2 秒、最大 35.0 秒",
                "定期取得: 96 回（取りに行けなかった 3 回）",
                "メッセージの届き方: FCM で起こされて 40 件、やり直しで 2 件、定期取得で 5 件",
                "定期取得で届いたものの遅れ: 中央値 7 分 1 秒、最大 1 時間 2 分",
            ),
            deliveryStatsLines(stats()),
        )
    }

    /** 遅れを測れた回が無ければ、起こされるまでの遅れと定期取得で届いたものの遅れの行を出さない。回数の行は 0 でも出す。 */
    @Test
    fun linesOmitDelaysWhenAbsent() {
        assertEquals(
            listOf(
                "FCM で起こされた回数: 0 回（high で送られた 0 回のうち normal へ引き下げ 0 回、取りに行けなかった 0 回）",
                "定期取得: 0 回（取りに行けなかった 0 回）",
                "メッセージの届き方: FCM で起こされて 0 件、やり直しで 1 件、定期取得で 0 件",
            ),
            deliveryStatsLines(emptyStats.copy(arrivedByRetry = 1)),
        )
    }

    /** 定期取得の回だけがある期間でも、記録が無い旨にはせず各行を出す。 */
    @Test
    fun linesAreShownWhenOnlyPeriodicRunsExist() {
        val lines = deliveryStatsLines(emptyStats.copy(periodicRuns = 4, failedPeriodicRuns = 1))

        assertTrue("定期取得: 4 回（取りに行けなかった 1 回）" in lines, "$lines")
        assertTrue("この期間の記録はありません。" !in lines, "$lines")
    }

    /** UnifiedPush と比べる行は出さない。 */
    @Test
    fun linesDoNotCompareWithUnifiedPush() {
        val lines = deliveryStatsLines(stats())

        assertTrue(lines.none { it.contains("UnifiedPush") }, "$lines")
        assertTrue(lines.none { it.contains("両方") }, "$lines")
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
