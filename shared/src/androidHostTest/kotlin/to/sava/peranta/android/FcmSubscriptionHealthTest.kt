package to.sava.peranta.android

import to.sava.peranta.ui.setup.FcmSetupState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 受信経路の計測に出す FCM の購読の区切り（[fcmSubscriptionSection]、§10.5）の組み立てと、購読の記録の照合
 * （[fcmRecordCheckOf]）、受信のセットアップの手順「FCM の購読」の状態（[fcmSetupStateOf]、§10.6）を検証する。
 */
class FcmSubscriptionHealthTest {

    private val desired = "upCurrent0001"

    /** 受信のセットアップで購読をやり直せる旨の文。 */
    private val resubscribeGuidance = "受信のセットアップ 手順1「FCM の購読」で購読をやり直せます。"

    private fun section(record: FcmRecordCheck, autoInit: Boolean? = true) =
        assertNotNull(fcmSubscriptionSection(FcmSubscriptionStatus.Expected(record, autoInit)))

    /** 突き合わせの進行（1 つ目）と依頼中の購読（2 つ目）の全組み合わせ。 */
    private val progressCombinations: List<Pair<Boolean, Boolean>> =
        listOf(false, true).flatMap { syncRunning -> listOf(false, true).map { awaiting -> syncRunning to awaiting } }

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

    /** 記録が無い・別の topic を指すときだけ、受信のセットアップの手順1「FCM の購読」で購読をやり直せる旨を添える。 */
    @Test
    fun resubscribeGuidanceOnlyForAbsentOrDifferentRecord() {
        FcmRecordCheck.entries.forEach { record ->
            val guided = resubscribeGuidance in section(record).lines
            val expected = record == FcmRecordCheck.ABSENT || record == FcmRecordCheck.DIFFERS

            assertEquals(expected, guided, "record=$record")
        }
    }

    /** 取りに行ける設定が無い端末と、Google Play 開発者サービスが無い端末は、進み具合に依らずその状態になる。 */
    @Test
    fun setupStateForUnconfiguredAndUnavailableIgnoresProgress() {
        progressCombinations.forEach { (syncRunning, awaiting) ->
            assertEquals(
                FcmSetupState.NOT_CONFIGURED,
                fcmSetupStateOf(FcmSubscriptionStatus.NotConfigured, syncRunning, awaiting),
                "syncRunning=$syncRunning awaiting=$awaiting",
            )
            assertEquals(
                FcmSetupState.NO_PLAY_SERVICES,
                fcmSetupStateOf(FcmSubscriptionStatus.Unavailable, syncRunning, awaiting),
                "syncRunning=$syncRunning awaiting=$awaiting",
            )
        }
    }

    /**
     * FCM を使う端末の手順「FCM の購読」の状態を、記録の照合・突き合わせの進行・依頼中の購読の組み合わせごとに決める。
     * - 依頼中の購読があれば、記録が一致していても依頼中（購読を終えたとは言えないため）。
     * - 記録が一致していれば、突き合わせが走っていても（起動のたびの突き合わせ等）購読済み。
     * - 記録が無い・違う・読めなくても、突き合わせが進行中なら依頼中（購読を終えるまでの一時的な状態のため）。
     * - 突き合わせが止まっていて記録が無い・違う・読めなければ、購読できていない（未達）。
     */
    @Test
    fun setupStateForExpectedFollowsRecordAndProgress() {
        val unmatched = listOf(FcmRecordCheck.ABSENT, FcmRecordCheck.DIFFERS, FcmRecordCheck.UNREADABLE)
        val cases: List<SetupStateCase> =
            listOf(
                SetupStateCase(FcmRecordCheck.MATCHES, syncRunning = false, awaiting = false, FcmSetupState.SUBSCRIBED),
                SetupStateCase(FcmRecordCheck.MATCHES, syncRunning = true, awaiting = false, FcmSetupState.SUBSCRIBED),
                SetupStateCase(FcmRecordCheck.MATCHES, syncRunning = false, awaiting = true, FcmSetupState.SUBSCRIBING),
                SetupStateCase(FcmRecordCheck.MATCHES, syncRunning = true, awaiting = true, FcmSetupState.SUBSCRIBING),
            ) + unmatched.flatMap { record ->
                listOf(
                    SetupStateCase(record, syncRunning = false, awaiting = false, FcmSetupState.NOT_SUBSCRIBED),
                    SetupStateCase(record, syncRunning = true, awaiting = false, FcmSetupState.SUBSCRIBING),
                    SetupStateCase(record, syncRunning = false, awaiting = true, FcmSetupState.SUBSCRIBING),
                    SetupStateCase(record, syncRunning = true, awaiting = true, FcmSetupState.SUBSCRIBING),
                )
            }

        cases.forEach { case ->
            assertEquals(
                case.expected,
                fcmSetupStateOf(
                    FcmSubscriptionStatus.Expected(case.record, autoInitEnabled = true),
                    syncRunning = case.syncRunning,
                    awaitingSubscription = case.awaiting,
                ),
                case.toString(),
            )
        }
    }

    /** 手順「FCM の購読」の状態を決める 1 通りの入力と、期待する状態。 */
    private data class SetupStateCase(
        val record: FcmRecordCheck,
        val syncRunning: Boolean,
        val awaiting: Boolean,
        val expected: FcmSetupState,
    )

    /** 記録の照合は、無い・同じ topic・違う topic を見分ける。 */
    @Test
    fun recordCheckComparesTopics() {
        assertEquals(FcmRecordCheck.ABSENT, fcmRecordCheckOf(desired, null))
        assertEquals(FcmRecordCheck.MATCHES, fcmRecordCheckOf(desired, desired))
        assertEquals(FcmRecordCheck.DIFFERS, fcmRecordCheckOf(desired, "upPrevious001"))
    }
}
