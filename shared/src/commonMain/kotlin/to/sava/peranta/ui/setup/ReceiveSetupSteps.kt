package to.sava.peranta.ui.setup

/**
 * 受信のセットアップ手順の番号・タイトル・説明文を単一所有する（§10.6）。
 * 動作チェックからの誘導文もこの定数から組み立て、手順名・番号の重複による齟齬を防ぐ。
 */
object ReceiveSetupSteps {

    const val FCM_ID: String = "fcm-subscription"
    const val SELF_TEST_ID: String = "receive-self-test"

    /** 手順の表示順。番号はこの並びの位置で決まる。 */
    val orderedIds: List<String> = listOf(
        FCM_ID,
        SELF_TEST_ID,
    )

    /** 手順番号（1 始まり）。未知の id はエラーにする。 */
    fun numberOf(id: String): Int {
        val index = orderedIds.indexOf(id)
        require(index >= 0) { "未知の受信セットアップ手順: $id" }
        return index + 1
    }

    /** 手順タイトル。未知の id はエラーにする。 */
    fun titleOf(id: String): String =
        when (id) {
            FCM_ID -> "FCM の購読"
            SELF_TEST_ID -> "受信テスト"
            else -> throw IllegalArgumentException("未知の受信セットアップ手順: $id")
        }

    /** 手順の説明文（手段の単一の置き場）。未知の id はエラーにする。 */
    fun descriptionOf(id: String): String =
        when (id) {
            FCM_ID ->
                "他の端末から届いたことを FCM で知らせてもらうため、この端末の受信 topic を購読します。" +
                    "購読はアプリが自動で行います。"
            SELF_TEST_ID ->
                "テスト通知を自分宛にサーバ経由で送り、FCM で起こされて受信できるかを確認します。"
            else -> throw IllegalArgumentException("未知の受信セットアップ手順: $id")
        }

    /** 手順 1 つを指す「手順N」の表記。未知の id はエラーにする。 */
    fun labelOf(id: String): String = "手順${numberOf(id)}"

    /** 手順を名指しする「手順N「タイトル」」の表記。未知の id はエラーにする。 */
    fun referenceTo(id: String): String = "${labelOf(id)}「${titleOf(id)}」"

    /** 「受信のセットアップ 手順N「タイトル」で直せます」形式の誘導文。 */
    fun guidanceTo(id: String): String = "受信のセットアップ ${referenceTo(id)}で直せます"
}
