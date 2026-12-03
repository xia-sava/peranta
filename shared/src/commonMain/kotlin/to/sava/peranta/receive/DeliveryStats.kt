package to.sava.peranta.receive

/** 1 時間のミリ秒。 */
private const val MILLIS_PER_HOUR: Long = 60 * 60 * 1000L

/** ntfy の時刻（UNIX 秒）をミリ秒へ直す倍率。 */
private const val MILLIS_PER_SECOND: Long = 1000L

/** 取りに行けなかった結果。やり直しの仕事の対象になる結果と同じ。 */
private val FAILED_WAKE_RESULTS = setOf(WakeResult.FETCH_FAILED, WakeResult.CURSOR_UNAVAILABLE, WakeResult.FAILED)

/** 受信経路の計測を集計する期間（§10.5）。 */
enum class DeliveryStatsPeriod(val millis: Long) {
    /** 直近 24 時間。 */
    LAST_24_HOURS(24 * MILLIS_PER_HOUR),

    /** 直近 7 日。FCM が優先度を引き下げるかどうかを決める傾向の期間に合わせる。 */
    LAST_7_DAYS(7 * 24 * MILLIS_PER_HOUR),
}

/** ミリ秒で表す値の中央値と最大値。 */
data class MillisSpread(val medianMillis: Long, val maxMillis: Long)

/**
 * 1 つの期間の受信経路の計測の集計（§10.5）。合否は持たない。
 *
 * FCM に起こされた回数は、受け口が起こされた時刻が期間に入るものを数え、debug ビルド限定の受け口から起こしたものは
 * 除く。その回に取りに行ったメッセージは、FCM の経路の受信処理として経路の比較に数える。
 * メッセージの経路の比較は、同じ payload（id と改版）の受信処理をまとめ、先着の時刻が期間に入るものを数える。
 * 先着は新規に処理した（[DeliveryOutcome.PROCESSED]）記録とし、無ければ最も早く受信処理へ渡した記録とする。
 */
data class DeliveryStats(
    val period: DeliveryStatsPeriod,
    /** FCM に起こされた回数。 */
    val fcmWakes: Int,
    /** そのうち、high で送られた回数。 */
    val highPriorityWakes: Int,
    /** high で送られたうち、normal で届いた回数。 */
    val downgradedWakes: Int,
    /** そのうち、取りに行けなかった回数（取得の失敗・カーソルを読めない・想定外の例外）。 */
    val failedWakes: Int,
    /**
     * 起こされるまでの遅れ（受け口が起こされた時刻 − ntfy が元メッセージを受け付けた時刻）。端末とサーバの時計の
     * ずれを含み、負にもなる。ntfy の時刻は秒単位のため、1 秒未満の分だけ大きく出る。元メッセージの時刻が無い
     * 回は数えず、1 回も無ければ null。
     */
    val wakeDelay: MillisSpread?,
    /** FCM の経路だけで届いたメッセージの数。 */
    val fcmOnly: Int,
    /** UnifiedPush の経路だけで届いたメッセージの数。 */
    val unifiedPushOnly: Int,
    /** 両方の経路で届いたメッセージの数。 */
    val bothRoutes: Int,
    /** そのうち、FCM の経路が先着だった数。 */
    val fcmFirst: Int,
    /** 両方の経路で届き、UnifiedPush が先着だったものについて、FCM の経路で届くまでの差。1 件も無ければ null。 */
    val fcmLateLag: MillisSpread?,
    /** 両方の経路で届き、FCM が先着だったものについて、UnifiedPush の経路で届くまでの差。1 件も無ければ null。 */
    val unifiedPushLateLag: MillisSpread?,
) {
    /** 期間に数えるものが 1 件でもあるか。 */
    val hasRecords: Boolean get() = fcmWakes > 0 || fcmOnly + unifiedPushOnly + bothRoutes > 0
}

/** [records] を、[now] を終わりとする各期間（[DeliveryStatsPeriod]）で集計する（§10.5）。 */
fun deliveryStats(records: List<DeliveryRecord>, now: Long): List<DeliveryStats> {
    val wakes = records.filterIsInstance<FcmWakeRecord>().filter { it.source == WakeSource.FCM }
    val arrivals = messageArrivals(records.filterIsInstance<ReceivedMessageRecord>())
    return DeliveryStatsPeriod.entries.map { period ->
        val since = now - period.millis
        statsOf(
            period = period,
            wakes = wakes.filter { it.receivedAtEpochMillis >= since },
            arrivals = arrivals.filter { it.first.receivedAtEpochMillis >= since },
        )
    }
}

/**
 * 同じ payload の受信処理をまとめたもの。[first] は先着の記録、[routes] は届いた経路、[secondRouteLagMillis] は
 * 先着からもう一方の経路で最初に届くまでの差（両方で届いたときだけ持つ）。
 */
private class MessageArrival(
    val first: ReceivedMessageRecord,
    val routes: Set<DeliveryRoute>,
    val secondRouteLagMillis: Long?,
)

/** payload を持つ記録を、payload の id と改版でまとめる。復号に至らなかった記録は比べられないため除く。 */
private fun messageArrivals(messages: List<ReceivedMessageRecord>): List<MessageArrival> =
    messages.filter { it.payloadId != null }
        .groupBy { it.payloadId to it.revision }
        .values
        .map { group ->
            val first = group.filter { it.outcome == DeliveryOutcome.PROCESSED }
                .minByOrNull { it.receivedAtEpochMillis }
                ?: group.minBy { it.receivedAtEpochMillis }
            MessageArrival(
                first = first,
                routes = group.mapTo(HashSet()) { it.route },
                secondRouteLagMillis = group.filter { it.route != first.route }
                    .minOfOrNull { it.receivedAtEpochMillis }
                    ?.let { it - first.receivedAtEpochMillis },
            )
        }

private fun statsOf(
    period: DeliveryStatsPeriod,
    wakes: List<FcmWakeRecord>,
    arrivals: List<MessageArrival>,
): DeliveryStats {
    val both = arrivals.filter { it.routes.size > 1 }
    val highPriority = wakes.filter { it.originalPriority == FcmPriority.HIGH }
    return DeliveryStats(
        period = period,
        fcmWakes = wakes.size,
        highPriorityWakes = highPriority.size,
        downgradedWakes = highPriority.count { it.priority == FcmPriority.NORMAL },
        failedWakes = wakes.count { it.result in FAILED_WAKE_RESULTS },
        wakeDelay = wakes.mapNotNull(::wakeDelayMillis).spreadOrNull(),
        fcmOnly = arrivals.count { it.routes == setOf(DeliveryRoute.FCM) },
        unifiedPushOnly = arrivals.count { it.routes == setOf(DeliveryRoute.UNIFIED_PUSH) },
        bothRoutes = both.size,
        fcmFirst = both.count { it.first.route == DeliveryRoute.FCM },
        fcmLateLag = both.secondRouteLagsAfter(DeliveryRoute.UNIFIED_PUSH).spreadOrNull(),
        unifiedPushLateLag = both.secondRouteLagsAfter(DeliveryRoute.FCM).spreadOrNull(),
    )
}

/** [firstRoute] が先着だったものの、もう一方の経路で届くまでの差。 */
private fun List<MessageArrival>.secondRouteLagsAfter(firstRoute: DeliveryRoute): List<Long> =
    filter { it.first.route == firstRoute }.mapNotNull { it.secondRouteLagMillis }

/** 起こされるまでの遅れ。元メッセージの時刻が無ければ null。 */
private fun wakeDelayMillis(wake: FcmWakeRecord): Long? =
    wake.messageEpochSeconds?.takeIf { it > 0 }?.let { wake.receivedAtEpochMillis - it * MILLIS_PER_SECOND }

/** 中央値と最大値。空なら null。 */
private fun List<Long>.spreadOrNull(): MillisSpread? =
    medianOrNull()?.let { MillisSpread(medianMillis = it, maxMillis = max()) }

/** 中央値。件数が偶数なら中央の 2 つの平均（0 へ向けて切り捨て）。空なら null。 */
private fun List<Long>.medianOrNull(): Long? {
    if (isEmpty()) return null
    val sorted = sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
}
