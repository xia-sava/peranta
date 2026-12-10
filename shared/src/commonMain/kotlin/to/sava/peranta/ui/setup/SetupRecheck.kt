package to.sava.peranta.ui.setup

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/** 自動再チェックの間隔。 */
internal const val FOLLOW_UP_RECHECK_INTERVAL_MILLIS: Long = 2_000L

/** 操作の直後に、動いている項目の有無に依らず行う自動再チェックの回数。 */
internal const val FOLLOW_UP_RECHECK_MIN_COUNT: Int = 3

/**
 * 動いている項目（[SetupItemUi.inProgress]）がある間に続ける自動再チェックの上限回数。間隔と合わせて 20 秒で、
 * Android の受信テストの待ち時間（10 秒）と FCM の購読 1 回の待ち時間（10 秒）を越えて結末まで追える長さにする。
 */
internal const val FOLLOW_UP_RECHECK_MAX_COUNT: Int = 10

/**
 * 反映を追いかける自動再チェックの進み具合。[done] は終えた回数、[minimum] は動いている項目の有無に依らず行う回数
 * （操作の直後は [FOLLOW_UP_RECHECK_MIN_COUNT]、読み直しで動いている項目を見つけて始めたときは 0）。
 */
internal data class FollowUpRecheck(val done: Int, val minimum: Int)

/**
 * [current] まで終えたあと、もう 1 回自動再チェックするか。[FollowUpRecheck.minimum] 回までは続け、そのあとは
 * [items] に動いている項目がある間だけ、[FOLLOW_UP_RECHECK_MAX_COUNT] 回まで続ける。
 */
internal fun continuesFollowUpRecheck(current: FollowUpRecheck, items: List<SetupItemUi>?): Boolean =
    current.done < current.minimum ||
        (current.done < FOLLOW_UP_RECHECK_MAX_COUNT && items.orEmpty().any { it.inProgress })

/**
 * 受信のセットアップ常設画面とウィザードが共有する、項目の読み直しの契機と自動再チェック。
 * 画面は [refreshTick] が変わるたびに [load] で項目を読み直し、[followUp] が変わるたびに [advance] を走らせる。
 *
 * 自動再チェックは、状態を変える操作の直後（[onActionInvoked]）に始める。加えて、操作以外の読み直し（画面を開いた
 * とき・画面に戻ったとき・「今すぐ再チェック」・ページの遷移）で動いている項目を見つけたときにも始める。どちらも
 * [FOLLOW_UP_RECHECK_MAX_COUNT] 回で打ち切り、自動再チェック自身の読み直しからは始め直さない。
 */
@Stable
internal class SetupRecheck {

    /** 読み直しの契機。変わるたびに画面が項目を読み直す。 */
    var refreshTick: Int by mutableStateOf(0)
        private set

    /** 進行中の自動再チェック。無ければ null。 */
    var followUp: FollowUpRecheck? by mutableStateOf(null)
        private set

    /** すぐに 1 回読み直す（「今すぐ再チェック」）。 */
    fun recheck() {
        refreshTick++
    }

    /** 状態を変える操作の直後。すぐに読み直し、少なくとも [FOLLOW_UP_RECHECK_MIN_COUNT] 回は追いかける。 */
    fun onActionInvoked() {
        refreshTick++
        followUp = FollowUpRecheck(done = 0, minimum = FOLLOW_UP_RECHECK_MIN_COUNT)
    }

    /**
     * [provider] から項目を読み直して返す。自動再チェックが進行していないときに始めた読み直しで、動いている項目が
     * あれば、自動再チェックを始める。
     */
    suspend fun load(provider: SetupItemsProvider): List<SetupItemUi> {
        val startedDuringFollowUp = followUp != null
        return provider.items().also { loaded ->
            if (!startedDuringFollowUp && followUp == null && loaded.any { it.inProgress }) {
                followUp = FollowUpRecheck(done = 0, minimum = 0)
            }
        }
    }

    /**
     * 自動再チェックを [current] から 1 回進める。間隔をおいてから、続けるなら（[continuesFollowUpRecheck]、判定には
     * [items] が返す今の項目を使う）読み直して次の回へ進め、続けないなら終える。間隔のあいだに自動再チェックが
     * 差し替わっていたら（操作の直後など）、何もせずに差し替わった側に任せる。
     */
    suspend fun advance(current: FollowUpRecheck, items: () -> List<SetupItemUi>?) {
        delay(FOLLOW_UP_RECHECK_INTERVAL_MILLIS)
        if (followUp != current) return
        if (!continuesFollowUpRecheck(current, items())) {
            followUp = null
            return
        }
        refreshTick++
        followUp = current.copy(done = current.done + 1)
    }
}
