package to.sava.peranta.android

import android.content.Context
import to.sava.peranta.ui.setup.SetupItemUi
import to.sava.peranta.ui.setup.SetupItemsProvider
import to.sava.peranta.ui.setup.receiveSetupItems

/**
 * 受信のセットアップ常設画面へ渡す [SetupItemUi] 列を組む供給元。
 * 実状態の判定・操作は [AndroidSetupProbe] に、UI モデルへの写し取りは commonMain の
 * [receiveSetupItems] に委ね、ここは両者をつなぐだけに留める。
 */
class AndroidReceiveSetupProvider(context: Context) : SetupItemsProvider {

    private val appContext = context.applicationContext
    private val probe = AndroidSetupProbe(appContext)

    override suspend fun items(): List<SetupItemUi> =
        receiveSetupItems(
            fcmState = probe.fcmSetupState(),
            selfTestStatus = PerantaSelfTest.status.value,
            onResubscribe = probe::resubscribeFcm,
            onRunSelfTest = probe::startSelfTest,
        )
}
