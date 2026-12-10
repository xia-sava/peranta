package to.sava.peranta

import android.app.Application
import to.sava.peranta.android.PerantaFcm
import to.sava.peranta.android.PerantaSend
import to.sava.peranta.platform.AndroidApp

/** Application Context を共有コードへ渡すためのエントリポイント。 */
class PerantaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AndroidApp.init(this)
        PerantaSend.configureLogging()
        PerantaSend.primeTimelineInBackground()
        // 起動のたびに FCM の購読と定期取得の仕事を設定と突き合わせる（§3.2「FCM 経由」）。前回の購読に失敗していれば、
        // ここでやり直す。
        PerantaFcm.requestSubscriptionSync(this)
    }
}
