package to.sava.peranta.ui.setup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReceiveSetupStepsTest {

    /** 手順は FCM の購読・受信テストの 2 つがこの順で並ぶ。 */
    @Test
    fun orderedIdsAreTheTwoStepsInOrder() {
        assertEquals(listOf("fcm-subscription", "receive-self-test"), ReceiveSetupSteps.orderedIds)
    }

    /** 番号は並び順に 1 始まりで振られる。 */
    @Test
    fun numberOfMatchesOrderedPosition() {
        assertEquals(1, ReceiveSetupSteps.numberOf(ReceiveSetupSteps.FCM_ID))
        assertEquals(2, ReceiveSetupSteps.numberOf(ReceiveSetupSteps.SELF_TEST_ID))
    }

    /** タイトルは画面の手順表示どおり。 */
    @Test
    fun titlesMatchSpecTable() {
        assertEquals("FCM の購読", ReceiveSetupSteps.titleOf(ReceiveSetupSteps.FCM_ID))
        assertEquals("受信テスト", ReceiveSetupSteps.titleOf(ReceiveSetupSteps.SELF_TEST_ID))
    }

    /** 手順 1 つの表記は番号を伴う「手順N」になる。 */
    @Test
    fun labelOfComposesStepNumber() {
        assertEquals("手順1", ReceiveSetupSteps.labelOf(ReceiveSetupSteps.FCM_ID))
        assertEquals("手順2", ReceiveSetupSteps.labelOf(ReceiveSetupSteps.SELF_TEST_ID))
    }

    /** 手順を名指しする表記は番号とタイトルを組み合わせる。 */
    @Test
    fun referenceToComposesNumberAndTitle() {
        assertEquals("手順1「FCM の購読」", ReceiveSetupSteps.referenceTo(ReceiveSetupSteps.FCM_ID))
    }

    /** 誘導文は番号とタイトルを組み合わせた定型文になる。 */
    @Test
    fun guidanceToComposesNumberAndTitle() {
        assertEquals(
            "受信のセットアップ 手順1「FCM の購読」で直せます",
            ReceiveSetupSteps.guidanceTo(ReceiveSetupSteps.FCM_ID),
        )
        assertEquals(
            "受信のセットアップ 手順2「受信テスト」で直せます",
            ReceiveSetupSteps.guidanceTo(ReceiveSetupSteps.SELF_TEST_ID),
        )
    }

    /** 各手順は説明文を持つ。 */
    @Test
    fun everyStepHasDescription() {
        ReceiveSetupSteps.orderedIds.forEach { id ->
            assertEquals(true, ReceiveSetupSteps.descriptionOf(id).isNotBlank())
        }
    }

    /** 未知の id は番号・タイトル・説明・表記・誘導文のいずれでもエラーにする。 */
    @Test
    fun unknownIdFails() {
        assertFailsWith<IllegalArgumentException> { ReceiveSetupSteps.numberOf("nope") }
        assertFailsWith<IllegalArgumentException> { ReceiveSetupSteps.titleOf("nope") }
        assertFailsWith<IllegalArgumentException> { ReceiveSetupSteps.descriptionOf("nope") }
        assertFailsWith<IllegalArgumentException> { ReceiveSetupSteps.labelOf("nope") }
        assertFailsWith<IllegalArgumentException> { ReceiveSetupSteps.referenceTo("nope") }
        assertFailsWith<IllegalArgumentException> { ReceiveSetupSteps.guidanceTo("nope") }
    }
}
