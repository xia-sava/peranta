package to.sava.peranta.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 受信経路の計測に出す FCM の購読の区切り（[fcmSubscriptionSection]、§10.5）の組み立てと、購読の記録の照合
 * （[fcmRecordCheckOf]）を検証する。合否は付けず、状態だけを並べる。
 */
class FcmSubscriptionHealthTest {

    private val desired = "upCurrent0001"

    /** 登録し直すと購読をやり直す旨の文に含まれる手順名。 */
    private val resubscribeMarker = "UnifiedPush の登録"

    private fun section(record: FcmRecordCheck, autoInit: Boolean? = true) =
        assertNotNull(fcmSubscriptionSection(FcmSubscriptionStatus.Expected(record, autoInit)))

    /** 購読すべき topic が無い（取りに行ける設定が揃っていない）端末では、区切りを作らない（計測の表示も出さない）。 */
    @Test
    fun unconfiguredHasNoSection() {
        assertNull(fcmSubscriptionSection(FcmSubscriptionStatus.NotConfigured))
    }

    /** Google Play 開発者サービスが無い端末では、FCM で起こされず定期取得だけで受信する旨の 1 行だけの区切りを作る。 */
    @Test
    fun unavailableShowsPlayServicesAbsentLine() {
        val section = assertNotNull(fcmSubscriptionSection(FcmSubscriptionStatus.Unavailable))

        assertEquals("FCM の購読", section.heading)
        assertEquals(
            listOf("Google Play 開発者サービス: なし（FCM で起こされず、定期取得だけで受信する）"),
            section.lines,
        )
    }

    /** 区切りは「FCM の購読」の見出しで、Google Play 開発者サービスの有無・購読の記録・自動の初期化を順に並べる。 */
    @Test
    fun sectionListsServicesRecordAndAutoInit() {
        val section = section(FcmRecordCheck.MATCHES)

        assertEquals("FCM の購読", section.heading)
        assertEquals(
            listOf(
                "Google Play 開発者サービス: あり",
                "購読の記録: 今の受信 topic の購読を依頼済み",
                "トークンの自動の初期化: 有効",
            ),
            section.lines,
        )
    }

    /** 購読の記録の照合は、一致・違う・無し・読めないのそれぞれを状態として出す。 */
    @Test
    fun recordStatesAreShown() {
        listOf(
            FcmRecordCheck.MATCHES to "購読の記録: 今の受信 topic の購読を依頼済み",
            FcmRecordCheck.DIFFERS to "購読の記録: 今の受信 topic と違う",
            FcmRecordCheck.ABSENT to "購読の記録: なし",
            FcmRecordCheck.UNREADABLE to "購読の記録: 読めませんでした",
        ).forEach { (record, line) -> assertTrue(line in section(record).lines, "record=$record") }
    }

    /** 自動の初期化は、有効・無効・確認できないのそれぞれを状態として出す。 */
    @Test
    fun autoInitStatesAreShown() {
        listOf(
            true to "トークンの自動の初期化: 有効",
            false to "トークンの自動の初期化: 無効",
            null to "トークンの自動の初期化: 確認できませんでした",
        ).forEach { (autoInit, line) ->
            assertTrue(line in section(FcmRecordCheck.MATCHES, autoInit).lines, "autoInit=$autoInit")
        }
    }

    /** 記録が無い・別の topic を指すときだけ、受信のセットアップで登録し直すと購読をやり直す旨を添える。 */
    @Test
    fun resubscribeGuidanceOnlyForAbsentOrDifferentRecord() {
        FcmRecordCheck.entries.forEach { record ->
            val guided = section(record).lines.any { it.contains(resubscribeMarker) }
            val expected = record == FcmRecordCheck.ABSENT || record == FcmRecordCheck.DIFFERS

            assertEquals(expected, guided, "record=$record")
        }
    }

    /** 記録の照合は、無い・同じ topic・違う topic を見分ける。 */
    @Test
    fun recordCheckComparesTopics() {
        assertEquals(FcmRecordCheck.ABSENT, fcmRecordCheckOf(desired, null))
        assertEquals(FcmRecordCheck.MATCHES, fcmRecordCheckOf(desired, desired))
        assertEquals(FcmRecordCheck.DIFFERS, fcmRecordCheckOf(desired, "upPrevious001"))
    }
}
