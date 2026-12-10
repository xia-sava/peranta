package to.sava.peranta.android

import android.content.Context
import android.content.pm.PackageManager
import androidx.work.await
import co.touchlab.kermit.Logger
import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.platform.failureForLog
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.platform.topicForLog
import to.sava.peranta.receive.DeliveryRoute
import to.sava.peranta.receive.FcmWakeRecord
import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollTrigger
import to.sava.peranta.ui.setup.FcmSetupState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration

/** Google Play 開発者サービスのパッケージ名。 */
private const val GMS_PACKAGE = "com.google.android.gms"

/** FCM のメッセージを送る側が持つ権限。Google Play 開発者サービスがこれを持っていれば FCM を使える。 */
private const val FCM_SEND_PERMISSION = "com.google.android.c2dm.permission.SEND"

/**
 * Google Play 開発者サービスがあり、FCM を使えるか。FCM の SDK が自分で確かめるときと同じ判定で、
 * Google Play 開発者サービスが FCM のメッセージを送る権限を持っているかを見る。
 */
private fun isGooglePlayServicesPresent(context: Context): Boolean =
    context.packageManager.checkPermission(FCM_SEND_PERMISSION, GMS_PACKAGE) == PackageManager.PERMISSION_GRANTED

/** すべての情報の消去の前半（[PerantaFcm.eraseLocalState]）から後半（[PerantaFcm.releaseRemoteState]）へ渡すもの。 */
class FcmRelease internal constructor(
    /** 購読済みの記録にあった topic。後半で購読を解除する。 */
    internal val topic: String?,
)

/**
 * FCM で起こされたときの取得と、定期取得と、FCM の購読の管理（§3.2「FCM 経由」）。判断は [PollWake] と
 * [FcmSubscriptionSync] が持ち、ここは Android と Firebase と WorkManager への配線だけを持つ。
 *
 * 購読を始めるときにだけ FCM のトークンを自動で作って保つよう切り替え、受信の準備（[pollReceiveTopicOf]）が揃わない
 * 端末（ペアリング前など）では Google と通信しない（マニフェストで自動の初期化を止めている）。受信 topic はどの端末も
 * 持つため、ペアリング済みの端末は受信端末として購読する。Google Play 開発者サービスの無い端末では FCM に触れない。
 */
object PerantaFcm {

    private val log = Logger.withTag("PerantaFcm")

    /**
     * 取得はプロセスの寿命のスコープで走らせる。受け口の処理枠が尽きても、WorkManager が仕事を止めても、消去のときも
     * 取り消さない。
     */
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /**
     * 購読の突き合わせ・古い topic の解除・時間内に終わらなかった購読のあとの失敗の始末を走らせるスコープ。
     * すべての情報の消去が進行中のものを取り消してから記録を消せるよう、取得のスコープとは分ける。
     */
    private val subscriptionScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /**
     * 定期取得の仕事について、判断（取りに行ってよいか）と WorkManager への登録・取り消しの依頼を 1 本ずつ行う排他。
     * すべての情報の消去での取り消しも、この排他の中で行う。消去は受信を閉じてから取り消すため、消去のあとにこの排他を
     * 取った判断は閉じたことを読んで何もせず、周期の仕事が残らない。WorkManager は依頼を出した順に処理する。
     *
     * この排他は単独で取る。購読の突き合わせ（[FcmSubscriptionSync]）・取得（[to.sava.peranta.receive.PollCatchUp]）・
     * 受信処理（[PerantaReceive]）の排他を握ったまま取らず、この排他の中でそれらを取らない。
     */
    private val periodicWorkMutex = Mutex()

    /**
     * 待つ時間のうちに終わらず、FCM の中で続いている購読の数。終わったら（成功・失敗とも）減らす。受信のセットアップの
     * 手順「FCM の購読」の状態（[setupState]）で、購読を依頼して結果を待っているかを見るのに使う。プロセスの中でだけ数える。
     */
    private val awaitedSubscriptions = AtomicInteger()

    @Volatile
    private var sharedSync: FcmSubscriptionSync? = null

    @Volatile
    private var sharedWake: PollWake? = null

    /** プロセス内で共有する購読の突き合わせ。排他を共有するため 1 つだけ作る。 */
    private fun subscriptionSync(appContext: Context): FcmSubscriptionSync =
        sharedSync ?: synchronized(this) {
            sharedSync ?: FcmSubscriptionSync(
                operations = FirebaseFcmOperations(appContext, log, awaitedSubscriptions) { what, block ->
                    launchSubscriptionWork(what, block)
                },
                record = SharedPreferencesFcmSubscriptionRecord(appContext),
                desiredTopic = { pollReceiveTopicOf(androidConfigRepository(appContext).load()) },
                isClosed = { PerantaReceive.isClosed },
                initializeCursor = { PerantaReceive.initializePollCursor(appContext) },
                clearCursor = { clearPollCursor(appContext) },
            ).also { sharedSync = it }
        }

    private fun pollWake(appContext: Context): PollWake =
        sharedWake ?: synchronized(this) {
            sharedWake ?: PollWake(
                scope = scope,
                catchUp = { trigger -> catchUp(appContext, trigger, DeliveryRoute.FCM) },
                scheduleRetry = { scheduleCatchUpWork(appContext) },
                recordWake = { record -> recordWake(appContext, record) },
                onCatchUpFinished = PerantaSelfTest::onPollWakeFinished,
            ).also { sharedWake = it }
        }

    /**
     * 起こされた 1 回を受信経路の計測として記録する（§3.2「受信経路の計測」）。受信を閉じたあとと、取りに行ける設定が
     * 無い端末では記録しない（[deliveryRecordingEnabled]）。記録の失敗はログに残して続ける。
     */
    private suspend fun recordWake(appContext: Context, record: FcmWakeRecord) {
        if (!deliveryRecordingEnabled(PerantaReceive.isClosed, androidConfigRepository(appContext).load())) return
        PerantaDeliveryRecords.record(appContext, record)
    }

    /**
     * FCM の購読の状態（動作チェックの受信経路の計測（§10.5）と、受信のセットアップ（§10.6）の元）を読む。
     * 購読すべき topic が無い端末と、Google Play 開発者サービスが無い端末では、購読の記録も自動の初期化も読まない。
     * 記録・自動の初期化を読めなかったときはログに残し、読めなかったものとして返す。
     */
    internal suspend fun subscriptionStatus(context: Context): FcmSubscriptionStatus {
        val appContext = context.applicationContext
        val desired = pollReceiveTopicOf(androidConfigRepository(appContext).load())
            ?: return FcmSubscriptionStatus.NotConfigured
        if (!isGooglePlayServicesPresent(appContext)) return FcmSubscriptionStatus.Unavailable
        val record = try {
            fcmRecordCheckOf(desired, SharedPreferencesFcmSubscriptionRecord(appContext).load())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to load fcm subscription record for health check (${failureForLog(error)})" }
            FcmRecordCheck.UNREADABLE
        }
        return FcmSubscriptionStatus.Expected(record, autoInitEnabled())
    }

    /**
     * 受信のセットアップの手順「FCM の購読」の状態（§10.6、[fcmSetupStateOf]）を読む。突き合わせの進み具合は、
     * 購読の状態（記録）を読む前と後の 2 回読み、どちらかで進行中なら進行中として扱う。前だけでは、記録を読む間に
     * 始まった購読し直し（記録を消してから購読する）を見落とし、後だけでは、記録を読んだあとで終わった突き合わせを
     * 見落として、どちらも読んだ記録と合わせて未達と取り違える。
     */
    internal suspend fun setupState(context: Context): FcmSetupState {
        val before = subscriptionProgress()
        val status = subscriptionStatus(context)
        val after = subscriptionProgress()
        return fcmSetupStateOf(
            status = status,
            syncRunning = before.syncRunning || after.syncRunning,
            awaitingSubscription = before.awaitingSubscription || after.awaitingSubscription,
        )
    }

    /** 購読の進み具合。[syncRunning] は突き合わせが進行中か、[awaitingSubscription] は結果を待っている購読があるか。 */
    private class SubscriptionProgress(val syncRunning: Boolean, val awaitingSubscription: Boolean)

    /** 今の購読の進み具合を読む。 */
    private fun subscriptionProgress(): SubscriptionProgress =
        SubscriptionProgress(
            syncRunning = isSubscriptionWorkRunning(),
            awaitingSubscription = awaitedSubscriptions.get() > 0,
        )

    /** 購読のスコープで、突き合わせ・購読し直し・古い topic の解除などがまだ走っているか。 */
    private fun isSubscriptionWorkRunning(): Boolean =
        subscriptionScope.coroutineContext.job.children.any { it.isActive }

    /**
     * トークンの自動の初期化が有効か。FCM が保存した切り替えを読むため、ディスクの読み込みを伴いうるとして [ioDispatcher] で
     * 読む。読めなかったときはログに残して null を返す。
     */
    private suspend fun autoInitEnabled(): Boolean? = withContext(ioDispatcher) {
        try {
            FirebaseMessaging.getInstance().isAutoInitEnabled
        } catch (error: Exception) {
            log.w { "failed to read fcm auto init (${failureForLog(error)})" }
            null
        }
    }

    /**
     * FCM（または debug ビルド限定の受け口）に起こされたときに、[trigger] をきっかけに受信 topic を取りに行く
     * （[PollWake.handle]）。[delivery] は FCM の配送の情報で、FCM 以外から起こされたときは null。
     * 受け取ったメッセージは、どちらから起こされても FCM の経路（[DeliveryRoute.FCM]）として受信経路の計測に記録する
     * （§3.2「受信経路の計測」）。取得が終わったら、どちらから起こされても、きっかけと結果を受信テストの判定へ渡す
     * （[PerantaSelfTest.onPollWakeFinished]、§10.5）。
     */
    suspend fun handleWake(context: Context, trigger: PollTrigger, delivery: FcmDelivery?) {
        pollWake(context.applicationContext).handle(trigger, delivery)
    }

    /**
     * やり直しの仕事（[PollCatchUpWorker]）を予約し、予約の完了を待つ。受信を閉じたあとは予約しない。
     * 予約できなかったときはログに残す。
     */
    suspend fun scheduleCatchUpWork(context: Context) {
        if (PerantaReceive.isClosed) return
        try {
            PollCatchUpWorker.enqueue(context.applicationContext).await()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to schedule poll catch-up work (${failureForLog(error)})" }
        }
    }

    /**
     * [trigger] をきっかけに取りに行く処理を、プロセスの寿命のスコープで始める。呼び出し側が待つのをやめても止めない。
     * [route] と結果は [catchUp] と同じ。
     */
    internal fun startCatchUp(
        context: Context,
        trigger: PollTrigger,
        route: DeliveryRoute,
    ): Deferred<PollCatchUpResult?> {
        val appContext = context.applicationContext
        return scope.async { catchUp(appContext, trigger, route) }
    }

    /**
     * [trigger] をきっかけに取りに行く（[PerantaReceive.catchUp]）。受け取ったメッセージは [route] の経路として受信経路の
     * 計測に記録する（§3.2「受信経路の計測」）。想定外の例外で終わったときはログに残して null を返す。
     * 解除すべき topic（[staleTopicAfterCatchUp]）があれば、取得の待ちとは別に解除を始める。
     */
    private suspend fun catchUp(appContext: Context, trigger: PollTrigger, route: DeliveryRoute): PollCatchUpResult? {
        val result = try {
            PerantaReceive.catchUp(appContext, trigger, route)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            // 例外そのものは流さない。ktor の例外メッセージには接続先 URL（＝完全な topic）が載る（§11）。
            log.w { "poll catch-up failed (${failureForLog(error)})" }
            null
        }
        staleTopicAfterCatchUp(result, trigger, PerantaReceive.isClosed)?.let { topic ->
            releaseStaleTopic(appContext, topic, resync = result is PollCatchUpResult.NotConfigured)
        }
        return result
    }

    /**
     * [topic] の FCM 購読を解除する処理を始める（[FcmSubscriptionSync.unsubscribeStale]）。購読済みの記録を消したとき、
     * または [resync] のときは、続けて突き合わせを行う。
     */
    private fun releaseStaleTopic(appContext: Context, topic: String, resync: Boolean) {
        launchSubscriptionWork("stale topic release") {
            val sync = subscriptionSync(appContext)
            val recordCleared = sync.unsubscribeStale(topic)
            if (recordCleared || resync) sync.reconcile()
        }
    }

    /**
     * 購読の突き合わせ（[FcmSubscriptionSync.reconcile]）をプロセスの寿命のスコープで始める。呼び出し側は終わりを
     * 待たずに戻ってよい。
     *
     * 突き合わせの前に、定期取得の仕事を登録・取り消しする（[updatePeriodicCatchUp]）。Google Play 開発者サービスの
     * 有無に依らず行う。受信を閉じたあとは、ここで戻って突き合わせもしない。
     *
     * 突き合わせのあとで、取りに行けるときはカーソルを置き（[PerantaReceive.initializePollCursor]。既にあれば残す）、
     * 取りに行ける設定が無いときはカーソルを消す。Google Play 開発者サービスの無い端末では突き合わせがカーソルに
     * 触れないため、定期取得が受信を設定した時点から取りに行けるようにし、設定が無くなったら古いカーソルを残さない。
     * カーソルの操作は進行中の取得の排他を待つため、突き合わせを遅らせないよう、突き合わせのあとに行う。
     */
    fun requestSubscriptionSync(context: Context): Job {
        val appContext = context.applicationContext
        return launchSubscriptionWork("subscription sync") { syncSubscription(appContext, forgetSubscription = false) }
    }

    /**
     * 定期取得の仕事の登録・取り消し、購読の突き合わせ、カーソルの操作をこの順に行う（[requestSubscriptionSync]）。
     * [forgetSubscription] のときは、突き合わせの前に購読済みの記録を消し、同じ topic でも購読し直す。
     * 受信を閉じたあとは、何もせず戻る。
     */
    private suspend fun syncSubscription(appContext: Context, forgetSubscription: Boolean) {
        val gate = updatePeriodicCatchUp(appContext)
        if (gate == PollReceiveGate.Closed) return
        val sync = subscriptionSync(appContext)
        if (forgetSubscription) sync.forgetSubscription()
        sync.reconcile()
        if (gate is PollReceiveGate.Open) {
            PerantaReceive.initializePollCursor(appContext)
        } else {
            clearPollCursor(appContext)
        }
    }

    /**
     * 取りに行ってよいか（[pollReceiveGate]）を読み、定期取得の仕事を登録・取り消しして（[periodicCatchUpActionOf]）、
     * 読んだ判断を返す。判断と依頼は [periodicWorkMutex] の中でまとめて行う。受信を閉じたあとは、設定を読まずに
     * [PollReceiveGate.Closed] を返す。
     */
    private suspend fun updatePeriodicCatchUp(appContext: Context): PollReceiveGate =
        periodicWorkMutex.withLock {
            if (PerantaReceive.isClosed) return@withLock PollReceiveGate.Closed
            pollReceiveGate(PerantaReceive.isClosed, androidConfigRepository(appContext).load())
                .also { gate -> applyPeriodicCatchUpAction(appContext, periodicCatchUpActionOf(gate)) }
        }

    /** 定期取得の仕事を [action] のとおり登録・取り消しし、WorkManager が受け付けるまで待つ。失敗はログに残して続ける。 */
    private suspend fun applyPeriodicCatchUpAction(appContext: Context, action: PeriodicCatchUpAction) {
        try {
            when (action) {
                PeriodicCatchUpAction.SCHEDULE -> PollPeriodicWorker.schedule(appContext).await()
                PeriodicCatchUpAction.CANCEL -> PollPeriodicWorker.cancel(appContext).await()
                PeriodicCatchUpAction.NONE -> Unit
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to apply poll periodic work action=$action (${failureForLog(error)})" }
        }
    }

    /**
     * 定期取得の 1 回（[PollPeriodicWorker]、§3.2「FCM 経由」）。購読の突き合わせを始め（終わりは待たない）、きっかけを
     * 持たずにカーソルから取りに行き、受け取ったメッセージを定期取得の経路（[DeliveryRoute.PERIODIC]）として記録する。
     * 取りに行った 1 回は、起こされた 1 回として記録する（[periodicWakeRecordOf]、§3.2「受信経路の計測」）。
     *
     * 取得と記録はプロセスの寿命のスコープでまとめて走らせ、終わりを待って取得の結果を返す。呼び出し側が待つのを
     * やめても止めない。取得に失敗しても、やり直しの仕事は予約しない。
     */
    internal suspend fun runPeriodicCatchUp(context: Context): PollCatchUpResult? {
        val appContext = context.applicationContext
        requestSubscriptionSync(appContext)
        val startedAt = nowEpochMillis()
        return scope.async {
            catchUp(appContext, PollTrigger(), DeliveryRoute.PERIODIC)
                .also { result -> recordWake(appContext, periodicWakeRecordOf(startedAt, result)) }
        }.await()
    }

    /**
     * 購読の突き合わせを始め、[RECEIVER_WAIT] だけ終わりを待つ。待ちきれなくても突き合わせは止めない。
     * 受け口の処理枠の中で呼ぶ。
     */
    suspend fun awaitSubscriptionSync(context: Context) {
        awaitWithinReceiverWait("subscription sync", requestSubscriptionSync(context))
    }

    /**
     * FCM のトークンが新しくなったときに、購読済みの記録を消してから突き合わせを行う（topic の購読はトークンに
     * 紐づくため、同じ topic でも購読し直す）。定期取得の仕事とカーソルには触れない。[RECEIVER_WAIT] だけ終わりを
     * 待ち、待ちきれなくても止めない。
     */
    suspend fun onTokenRefreshed(context: Context) {
        val appContext = context.applicationContext
        val job = launchSubscriptionWork("token refresh") {
            val sync = subscriptionSync(appContext)
            sync.forgetSubscription()
            sync.reconcile()
        }
        awaitWithinReceiverWait("token refresh", job)
    }

    /**
     * 受信のセットアップの「購読をやり直す」（§10.6）。購読の突き合わせと同じ順（[syncSubscription]）で、突き合わせの
     * 前に購読済みの記録を消し、同じ topic でも購読し直す。終わりは待たない。
     */
    fun resubscribe(context: Context) {
        val appContext = context.applicationContext
        launchSubscriptionWork("resubscribe") { syncSubscription(appContext, forgetSubscription = true) }
    }

    /**
     * すべての情報の消去の前半（§11）。受信を閉じた（[PerantaReceive.close]）あとに呼ぶ。進行中の購読の突き合わせを
     * 取り消してから、購読済みの記録を読んで消し、トークンの自動の初期化を無効に戻し、カーソルを消して、やり直しの
     * 仕事と定期取得の仕事を取り消す。カーソルの消去は進行中の取得が終わるのを待つため、その取得が失敗して予約した
     * 仕事もここで取り消せる。定期取得の仕事は、登録の判断と同じ排他（[periodicWorkMutex]）の中で取り消す。
     * Google 側の登録を手放す後半（[releaseRemoteState]）へ渡すものを返す。
     */
    suspend fun eraseLocalState(context: Context): FcmRelease {
        val appContext = context.applicationContext
        subscriptionScope.coroutineContext.cancelChildren()
        val topic = subscriptionSync(appContext).eraseLocal()
        clearPollCursor(appContext)
        PollCatchUpWorker.cancelAll(appContext)
        periodicWorkMutex.withLock { PollPeriodicWorker.cancelAll(appContext) }
        return FcmRelease(topic)
    }

    /**
     * すべての情報の消去の後半（§11）。端末内の消去をすべて済ませてから呼ぶ。記録にあった topic の購読の解除・
     * トークンの削除・インストールの削除を、1 回ずつ時間を区切って最善努力で行う（[FcmSubscriptionSync.releaseRemote]）。
     */
    suspend fun releaseRemoteState(context: Context, release: FcmRelease) {
        subscriptionSync(context.applicationContext).releaseRemote(release.topic)
    }

    /** カーソルを消す。消せなかったときはログに残して続ける。 */
    private suspend fun clearPollCursor(appContext: Context) {
        try {
            PerantaReceive.clearPollCursor(appContext)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to clear poll cursor (${failureForLog(error)})" }
        }
    }

    /** [block] を購読のスコープで始める。想定外の例外はログに残し、プロセスを落とさない（[what] はログに出す名前）。 */
    private fun launchSubscriptionWork(what: String, block: suspend () -> Unit): Job =
        subscriptionScope.launch {
            try {
                block()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                log.w { "fcm $what failed (${failureForLog(error)})" }
            }
        }

    /** [job] の終わりを [RECEIVER_WAIT] だけ待つ。待ちきれなければログに残し、[job] は止めない。 */
    private suspend fun awaitWithinReceiverWait(what: String, job: Job) {
        if (withTimeoutOrNull(RECEIVER_WAIT) { job.join() } == null) {
            log.i { "fcm $what still running after $RECEIVER_WAIT" }
        }
    }
}

/**
 * Firebase の SDK による [FcmOperations]。[launchWork] は、時間内に終わらなかった操作があとで失敗したときの始末を、
 * 名前（ログに出す）を付けて始める。[awaitedSubscriptions] は、時間内に終わらなかった購読を、終わるまで数える。
 */
private class FirebaseFcmOperations(
    private val context: Context,
    private val log: Logger,
    private val awaitedSubscriptions: AtomicInteger,
    private val launchWork: (what: String, block: suspend () -> Unit) -> Unit,
) : FcmOperations {

    override fun isAvailable(): Boolean = isGooglePlayServicesPresent(context)

    /** 切り替えは FCM が保存し、次の起動からも効く。既にそうなら書き込まない。 */
    override fun setAutoInit(enabled: Boolean): Boolean =
        try {
            FirebaseMessaging.getInstance()
                .takeIf { it.isAutoInitEnabled != enabled }
                ?.let {
                    it.isAutoInitEnabled = enabled
                    log.i { "fcm auto init ${if (enabled) "enabled" else "disabled"}" }
                }
            true
        } catch (error: Exception) {
            log.w { "failed to switch fcm auto init (${failureForLog(error)})" }
            false
        }

    override suspend fun subscribe(
        topic: String,
        timeout: Duration,
        onLateFailure: suspend () -> Unit,
    ): FcmTaskResult =
        runFcmTask("subscribe topic=${topicForLog(topic)}", timeout, onLateFailure, awaitedSubscriptions) {
            FirebaseMessaging.getInstance().subscribeToTopic(topic)
        }

    override suspend fun unsubscribe(topic: String, timeout: Duration): FcmTaskResult =
        runFcmTask("unsubscribe topic=${topicForLog(topic)}", timeout) {
            FirebaseMessaging.getInstance().unsubscribeFromTopic(topic)
        }

    // インストール ID による登録（firebase_messaging_installation_id_enabled）を有効にしない構成では、トークンを消す
    // API はこれで、後継の unregister() は使えない（例外で終わる）。
    @Suppress("DEPRECATION")
    override suspend fun deleteToken(timeout: Duration): FcmTaskResult =
        runFcmTask("delete token", timeout) { FirebaseMessaging.getInstance().deleteToken() }

    override suspend fun deleteInstallation(timeout: Duration): FcmTaskResult =
        runFcmTask("delete installation", timeout) { FirebaseInstallations.getInstance().delete() }

    /**
     * FCM の操作 [start] を始めて、[timeout] まで終わりを待つ。失敗・時間切れはログに残す（[what] はログに出す操作の
     * 名前）。時間切れでも操作そのものは FCM の中で続くため、そのときだけ終わりを見届け（[watchLateOutcome]）、
     * あとで失敗で終わったらログに残して [onLateFailure] を始める。[lateCount] を渡すと、時間切れの操作を終わるまで数える。
     * 例外そのものは流さない。topic 名の検査の例外などは完全な topic を載せる（§11）。
     */
    private suspend fun runFcmTask(
        what: String,
        timeout: Duration,
        onLateFailure: (suspend () -> Unit)? = null,
        lateCount: AtomicInteger? = null,
        start: () -> Task<*>,
    ): FcmTaskResult =
        try {
            val task = start()
            if (withTimeoutOrNull(timeout) { task.awaitCompletion() } != null) {
                FcmTaskResult.COMPLETED
            } else {
                log.w { "fcm $what still pending after $timeout" }
                watchLateOutcome(what, task, onLateFailure, lateCount)
                FcmTaskResult.PENDING
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "fcm $what failed (${failureForLog(error)})" }
            FcmTaskResult.FAILED
        }

    /**
     * 時間内に終わらなかった [task] の終わりを見届け、失敗で終わったらログに残して [onLateFailure] を始める。
     * [lateCount] があれば、見届け始めるときに増やし、終わったら（成功・失敗とも）減らす。見届けを始められなかった
     * （完了の知らせの登録が例外で終わった）ときも減らし、減らすのは 1 回だけにする。
     */
    private fun watchLateOutcome(
        what: String,
        task: Task<*>,
        onLateFailure: (suspend () -> Unit)?,
        lateCount: AtomicInteger?,
    ) {
        val released = AtomicBoolean(false)
        val release: () -> Unit = {
            if (released.compareAndSet(false, true)) lateCount?.decrementAndGet()
        }
        lateCount?.incrementAndGet()
        try {
            task.addOnCompleteListener(Runnable::run) { done ->
                release()
                if (done.isSuccessful) {
                    log.i { "fcm $what finished after the wait" }
                    return@addOnCompleteListener
                }
                val failure = done.exception?.let(::failureForLog) ?: if (done.isCanceled) "canceled" else "failed"
                log.w { "fcm $what failed after the wait ($failure)" }
                onLateFailure?.let { launchWork("late $what failure", it) }
            }
        } catch (error: RuntimeException) {
            release()
            throw error
        }
    }

    /**
     * [Task] が成功で終わるのを待つ。失敗・取り消しで終わったら例外を投げる。[Task] の取り消しは待つ側の取り消しでは
     * ないため、[CancellationException] にはしない。待つ側が取り消されても [Task] 自体は止まらない。
     * 完了の知らせは [Task] を終えたスレッドでそのまま受ける。
     */
    private suspend fun Task<*>.awaitCompletion(): Unit = suspendCancellableCoroutine { continuation ->
        addOnCompleteListener(Runnable::run) { task ->
            when {
                task.isSuccessful -> continuation.resume(Unit)
                else -> continuation.resumeWithException(
                    task.exception ?: IllegalStateException("fcm task ${if (task.isCanceled) "canceled" else "failed"}"),
                )
            }
        }
    }
}
