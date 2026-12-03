package to.sava.peranta.ui

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import to.sava.peranta.platform.failureForLog
import to.sava.peranta.receive.DeliveryRecord
import to.sava.peranta.receive.DeliveryStats
import to.sava.peranta.receive.DeliveryStatsPeriod
import to.sava.peranta.receive.MillisSpread
import to.sava.peranta.receive.deliveryStats
import kotlin.math.absoluteValue

/** 受信経路の計測の表示の id。 */
const val DELIVERY_REPORT_ID: String = "delivery-routes"

/** 受信経路の計測の表示の見出し。 */
private const val DELIVERY_REPORT_TITLE: String = "受信経路の計測"

/** 受信経路の計測の読み方の注意。 */
private const val DELIVERY_REPORT_NOTE: String =
    "FCM の購読の状態と、FCM と UnifiedPush（ntfy アプリ）でメッセージがどう届いたかの記録の集計です。" +
        "合否は判定しません。起こされるまでの遅れには、端末とサーバの時計のずれが含まれます。"

/** 期間に数えるものが無いときの文。 */
private const val NO_RECORDS_LINE: String = "この期間の記録はありません。"

/** 記録を読めなかったときの文。 */
private const val UNREADABLE_NOTE: String = "メッセージの届き方の記録を読めませんでした。"

private const val MILLIS_PER_TENTH: Long = 100L
private const val MILLIS_PER_SECOND: Long = 1_000L
private const val MILLIS_PER_MINUTE: Long = 60_000L
private const val TENTHS_PER_SECOND: Long = 10L
private const val TENTHS_PER_MINUTE: Long = 600L
private const val SECONDS_PER_MINUTE: Long = 60L
private const val SECONDS_PER_HOUR: Long = 3_600L
private const val MINUTES_PER_HOUR: Long = 60L

/**
 * 各期間の集計 [stats] を、動作チェックの計測の表示にする（§10.5）。[statusSections]（FCM の購読の状態など）は
 * 集計の前に並べる。
 */
fun deliveryStatsReport(
    stats: List<DeliveryStats>,
    statusSections: List<HealthReportSection> = emptyList(),
): HealthReport = HealthReport(
    id = DELIVERY_REPORT_ID,
    title = DELIVERY_REPORT_TITLE,
    note = DELIVERY_REPORT_NOTE,
    sections = statusSections +
        stats.map { HealthReportSection(heading = periodHeading(it.period), lines = deliveryStatsLines(it)) },
)

/** 記録を読めなかったときの、受信経路の計測の表示。[statusSections]（FCM の購読の状態など）はそのまま並べる。 */
fun deliveryRecordsUnreadableReport(statusSections: List<HealthReportSection> = emptyList()): HealthReport =
    HealthReport(
        id = DELIVERY_REPORT_ID,
        title = DELIVERY_REPORT_TITLE,
        note = UNREADABLE_NOTE,
        sections = statusSections,
    )

private fun periodHeading(period: DeliveryStatsPeriod): String = when (period) {
    DeliveryStatsPeriod.LAST_24_HOURS -> "直近 24 時間"
    DeliveryStatsPeriod.LAST_7_DAYS -> "直近 7 日"
}

/**
 * 受信経路の計測の表示を組む（§10.5）。[loadRecords] で [now] 時点の保持期間内の記録を読んで集計し、
 * [statusSections]（FCM の購読の状態など）を集計の前に並べる。記録を読めなかったときはログに残し、
 * [statusSections] に読めなかった旨を添えた表示（[deliveryRecordsUnreadableReport]）にする。取り消しはそのまま伝える。
 */
suspend fun deliveryReport(
    now: Long,
    statusSections: List<HealthReportSection>,
    loadRecords: suspend (now: Long) -> List<DeliveryRecord>,
    log: Logger = Logger.withTag("DeliveryReport"),
): HealthReport =
    try {
        deliveryStatsReport(deliveryStats(loadRecords(now), now), statusSections)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        log.w { "failed to load delivery records (${failureForLog(error)})" }
        deliveryRecordsUnreadableReport(statusSections)
    }

/** 1 つの期間の集計を行に並べる。数えるものが無ければその旨の 1 行にする。 */
internal fun deliveryStatsLines(stats: DeliveryStats): List<String> {
    if (!stats.hasRecords) return listOf(NO_RECORDS_LINE)
    return listOfNotNull(
        "FCM で起こされた回数: ${stats.fcmWakes} 回（high で送られた ${stats.highPriorityWakes} 回のうち " +
            "normal へ引き下げ ${stats.downgradedWakes} 回、取りに行けなかった ${stats.failedWakes} 回）",
        stats.wakeDelay?.let { "起こされるまでの遅れ: ${spreadText(it)}" },
        "メッセージの届き方: 両方 ${stats.bothRoutes} 件、FCM だけ ${stats.fcmOnly} 件、" +
            "UnifiedPush だけ ${stats.unifiedPushOnly} 件",
        "両方で届いたもの: FCM が先 ${stats.fcmFirst} 件、UnifiedPush が先 ${stats.bothRoutes - stats.fcmFirst} 件"
            .takeIf { stats.bothRoutes > 0 },
        stats.fcmLateLag?.let { "FCM が後だった件の差: ${spreadText(it)}" },
        stats.unifiedPushLateLag?.let { "UnifiedPush が後だった件の差: ${spreadText(it)}" },
    )
}

/** 中央値と最大値の表記。 */
private fun spreadText(spread: MillisSpread): String =
    "中央値 ${formatDurationMillis(spread.medianMillis)}、最大 ${formatDurationMillis(spread.maxMillis)}"

/**
 * 時間の長さ [millis] の表記。1 分未満は 0.1 秒単位（「1.2 秒」）、1 時間未満は「1 分 5 秒」、それ以上は
 * 「2 時間 5 分」とし、いずれも四捨五入する。負の値（時計のずれによるもの）は「-」を付ける。
 */
internal fun formatDurationMillis(millis: Long): String {
    val magnitude = millis.absoluteValue
    val tenths = (magnitude + MILLIS_PER_TENTH / 2) / MILLIS_PER_TENTH
    val seconds = (magnitude + MILLIS_PER_SECOND / 2) / MILLIS_PER_SECOND
    val minutes = (magnitude + MILLIS_PER_MINUTE / 2) / MILLIS_PER_MINUTE
    val text = when {
        tenths < TENTHS_PER_MINUTE -> "${tenths / TENTHS_PER_SECOND}.${tenths % TENTHS_PER_SECOND} 秒"
        seconds < SECONDS_PER_HOUR -> "${seconds / SECONDS_PER_MINUTE} 分 ${seconds % SECONDS_PER_MINUTE} 秒"
        else -> "${minutes / MINUTES_PER_HOUR} 時間 ${minutes % MINUTES_PER_HOUR} 分"
    }
    return if (millis < 0 && tenths > 0) "-$text" else text
}
