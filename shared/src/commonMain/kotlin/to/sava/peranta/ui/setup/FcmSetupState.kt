package to.sava.peranta.ui.setup

/**
 * 受信のセットアップの手順「FCM の購読」の状態（§10.6）。値は各プラットフォームが購読の記録と
 * 突き合わせの進み具合から決め、[receiveSetupItems] が手順の表示へ写す。
 */
enum class FcmSetupState {

    /**
     * 購読の記録が今の受信 topic を指し、結果を待っている購読も無い。記録は購読を FCM へ依頼できた時点で置くため、
     * 購読を終えたか、FCM へ依頼済みであることを表す。
     */
    SUBSCRIBED,

    /** 購読を依頼して結果を待っている、または突き合わせが進行中で、まだ購読を終えていない。 */
    SUBSCRIBING,

    /** 突き合わせが止まっていて、購読の記録が無い・別の topic を指す・読めない。 */
    NOT_SUBSCRIBED,

    /** Google Play 開発者サービスが無く、FCM で起こされない。定期取得だけで受信する。 */
    NO_PLAY_SERVICES,

    /** 取りに行ける設定が揃っておらず、購読すべき topic が無い。 */
    NOT_CONFIGURED,
}
