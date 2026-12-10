package to.sava.peranta.android

import android.content.Context
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.config.PipelineKey
import to.sava.peranta.blob.AutoFetchRole
import to.sava.peranta.config.messageCipher
import to.sava.peranta.config.notifiesOnReceive
import to.sava.peranta.config.toPipelineKey
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.net.KtorNtfyClient
import to.sava.peranta.net.NtfyEvent
import to.sava.peranta.net.SELF_TEST_MARKER_PREFIX
import to.sava.peranta.net.createNtfyHttpClient
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.receive.DeliveryRoute
import to.sava.peranta.receive.FileSeenIdStore
import to.sava.peranta.receive.LocalDismissCommandExecutor
import to.sava.peranta.receive.PollCatchUp
import to.sava.peranta.receive.PollCatchUpResult
import to.sava.peranta.receive.PollCursor
import to.sava.peranta.receive.PollTrigger
import to.sava.peranta.receive.ReceiveOutcome
import to.sava.peranta.receive.ReceivePipeline
import to.sava.peranta.receive.RevisionRefresh
import to.sava.peranta.receive.RoutingCommandExecutor
import to.sava.peranta.receive.TimelineOperations
import to.sava.peranta.receive.isRevisionImagesCurrent
import to.sava.peranta.receive.notificationDisplayFor
import to.sava.peranta.receive.publishingCommandAcknowledger
import to.sava.peranta.receive.receivedMessageRecordOf
import to.sava.peranta.receive.revisionRefreshFor
import to.sava.peranta.receive.seenIdFileIn
import to.sava.peranta.roster.RosterFetchResult
import to.sava.peranta.roster.RosterStore
import to.sava.peranta.send.CommandAckTracker
import to.sava.peranta.send.CommandSender
import to.sava.peranta.send.ntfyCommandAckHistory
import to.sava.peranta.send.SendPipeline
import to.sava.peranta.timeline.ErrorKind
import to.sava.peranta.timeline.ReceivedNotification
import to.sava.peranta.timeline.TimelineItem
import to.sava.peranta.ui.AppFilterController
import to.sava.peranta.ui.TimelineActions
import to.sava.peranta.ui.notificationImage
import to.sava.peranta.ui.senderIcon
import to.sava.peranta.ui.shell.RosterUi
import kotlin.time.Duration.Companion.milliseconds

/** イベントに詰める固定 topic ラベル。エンドポイント URL は秘匿するため運搬に含めない（§16）。 */
private const val EVENT_TOPIC_LABEL = "unifiedpush"

/**
 * Android 受信側のプロセス内シングルトン。UnifiedPush のコールバックと、FCM で起こされたときの取得
 * （[catchUp]、§3.2「FCM 経由」）から駆動される。
 * 単一の [ReceivePipeline] を保持し、Envelope 文字列の復号 → 宛先検証 → 失効判定 → タイムライン反映を委ね、
 * 反映された通知は OS 通知として表示する（§3.2）。送信側とタイムライン（JSONL）を共有し、
 * 受信・送信・エラーを同一履歴に載せる（§10.1）。
 * StateFlow [items] を UI が購読することで、受信のたびにタイムラインが即時更新される。
 * パイプラインを共有することで seenIds も共有され、並行して届く同一 id メッセージの重複追記を防ぐ。
 * 2 つの経路から同じメッセージが届いても、後から届いた方は重複として捨てられる（§3.4）。
 * どの経路から渡したメッセージがどう扱われたかは、受信経路の計測として記録する（§3.2「受信経路の計測」）。
 */
object PerantaReceive {

    private val log = Logger.withTag("PerantaReceive")
    private val mutex = Mutex()
    private var pipeline: ReceivePipeline? = null
    private var pipelineConfigKey: PipelineKey? = null
    private val commandScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val httpClient by lazy { createNtfyHttpClient() }

    /**
     * 受信を閉じたか（[close]）。閉じたあとは受信処理も取得もパイプラインの組み立ても行わない。
     * 書き換えは [mutex] の中で行い、読むのはどこからでもよい。
     */
    @Volatile
    private var closed = false

    /** 送ったコマンドへの応答待ち（§3.4）。コマンドの送信と応答の受信をまたぐため、プロセス内で 1 つを共有する。 */
    @Volatile
    private var ackTracker: CommandAckTracker? = null

    /**
     * FCM で起こされたときの取得（§3.2「FCM 経由」）。取得とカーソルの操作を直列化する排他を共有するため、
     * プロセス内で 1 つを使う。
     */
    @Volatile
    private var pollCatchUp: PollCatchUp? = null

    /** 受信を閉じたか（[close]）。 */
    internal val isClosed: Boolean get() = closed

    /** 受信・送信・エラーを載せた現在のタイムライン。UI はこれを購読する。 */
    val items: StateFlow<List<TimelineItem>> get() = PerantaSend.timelineFeed.items

    /**
     * 受信設定が揃った端末の起動時に履歴を読み込み、以後の受信で即時更新できるよう待機状態にする。
     * 何度呼んでもパイプラインは 1 つに保たれる（プロセス内シングルトン）。設定不足なら何もしない。
     */
    suspend fun prime(context: Context) {
        val appContext = context.applicationContext
        val config = androidConfigRepository(appContext).load()
        if (!config.isReadyForUnifiedPushReceive) {
            log.w { "receive not configured; skipping prime" }
            return
        }
        mutex.withLock { pipelineLocked(appContext, config) } ?: run {
            log.i { "receive closed; skipping prime" }
            return
        }
        announcePresence(appContext)
    }

    /**
     * 受信を閉じる（§11「すべての情報の消去」）。受信処理の排他の中でパイプラインを捨てて閉じた印を立て、以後この
     * プロセスでは受信処理（[handleEnvelope]・[catchUp]）もパイプラインの組み立ても行わない。進行中の受信処理は
     * 終わるのを待つ。消したあとに履歴・重複排除キー・カーソルが書き戻らないよう、消去の前に呼ぶ。
     * 閉じたプロセスは開き直さない（消去のあとはアプリを終了する）。
     */
    suspend fun close() {
        mutex.withLock {
            closed = true
            pipeline = null
            pipelineConfigKey = null
        }
    }

    /**
     * 保持中の受信パイプラインを破棄する。次回の [prime] / [handleEnvelope] / [dismissSourceNotification]
     * などで最新設定から作り直される。
     * 設定変更後、Activity 再生成（recreate）だけではプロセス内シングルトンの状態が更新されないため、
     * その直前に呼んで確実に最新設定を反映させる。
     */
    suspend fun reset() {
        mutex.withLock {
            pipeline = null
            pipelineConfigKey = null
        }
    }

    /**
     * 設定がパイプライン構成（[PipelineKey]）に影響する形で変わっていたら、保持中の受信
     * パイプラインを破棄して最新設定で組み直す。変わっていなければ何もしない。
     * 鍵の作成・作り直しの即時反映（§10.2）に使う。Activity の再生成を伴わない。
     */
    suspend fun rebuildIfPipelineConfigChanged(context: Context) {
        val appContext = context.applicationContext
        val repo = androidConfigRepository(appContext)
        val nextKey = repo.loadWithDeviceId().toPipelineKey()
        val unchanged = mutex.withLock {
            if (pipeline != null && pipelineConfigKey == nextKey) return@withLock true
            pipeline = null
            pipelineConfigKey = null
            false
        }
        if (unchanged) return
        prime(appContext)
    }

    /**
     * UnifiedPush で受け取った 1 メッセージ（暗号文 Envelope 文字列）を処理する。
     * 復号 → 宛先検証 → 失効判定 → タイムライン反映を受信中核に委ね、
     * 反映されたアイテムを OS 通知として表示する（§3.2）。設定不足なら復号できないため何もしない。
     * 受信を閉じたあと（[close]）も何もしない。
     * 処理の結果は受信経路の計測として記録する（[recordReceived]、§3.2「受信経路の計測」）。
     */
    suspend fun handleEnvelope(context: Context, rawMessage: String) {
        val appContext = context.applicationContext
        val config = androidConfigRepository(appContext).load()
        if (!config.isReadyForUnifiedPushReceive) {
            log.w { "receive not configured; dropping incoming message" }
            return
        }
        mutex.withLock {
            val held = pipelineLocked(appContext, config) ?: run {
                log.i { "receive closed; dropping incoming message" }
                return
            }
            val receivedAt = nowEpochMillis()
            val outcome = held.handleEvent(eventFor(rawMessage, receivedAt))
            recordReceived(appContext, config, DeliveryRoute.UNIFIED_PUSH, receivedAt, outcome)
        }
    }

    /**
     * FCM で起こされたときに受信 topic を ntfy へ取りに行き、受け取ったメッセージを受信処理へ渡す
     * （§3.2「FCM 経由」、[PollCatchUp.catchUp]）。受信を閉じたあと（[close]）と、取りに行ける設定
     * （[pollReceiveTopicOf]）が揃っていないときは取りに行かず、[PollCatchUpResult.NotConfigured] を返す
     * （[pollReceiveGate]）。受け取ったメッセージは、[route] の経路として受信経路の計測に記録する
     * （[handlePolledEvent]、§3.2「受信経路の計測」）。
     *
     * 取りに行く前に受信パイプラインを用意し（[preparePipelineForPoll]）、組めなければ例外を投げる。組めないまま
     * 取りに行くと、受信処理へ渡せなかったメッセージの先へカーソルが進むため。例外のときカーソルは動かず、呼び出し側が
     * やり直す。用意が済んだら受信処理の排他（[mutex]）を放してから取りに行き、受け取ったメッセージを渡すときに
     * また取る。その排他を握ったまま呼ばない。
     */
    suspend fun catchUp(context: Context, trigger: PollTrigger, route: DeliveryRoute): PollCatchUpResult {
        val appContext = context.applicationContext
        when (pollReceiveGate(closed, androidConfigRepository(appContext).load())) {
            PollReceiveGate.Closed -> {
                log.i { "receive closed; skipping poll" }
                return PollCatchUpResult.NotConfigured
            }

            PollReceiveGate.NotConfigured -> {
                log.i { "poll receive not configured; skipping poll" }
                return PollCatchUpResult.NotConfigured
            }

            is PollReceiveGate.Open -> Unit
        }
        preparePipelineForPoll(appContext)
        return pollCatchUp(appContext).catchUp(trigger) { event -> handlePolledEvent(appContext, event, route) }
    }

    /**
     * 取りに行く前に、受信パイプラインを保持していなければ組んで履歴を読み込む。受信設定が足りない・受信を閉じた・
     * 組む途中で失敗したときは例外を投げる。受信処理と同じ排他（[mutex]）の中で行い、終えたら放す。
     */
    private suspend fun preparePipelineForPoll(appContext: Context) {
        mutex.withLock { pollDeliveryPipelineLocked(appContext, androidConfigRepository(appContext).load()) }
    }

    /**
     * 受信を設定した時点（FCM の購読を始めた時点を含む）としてカーソルを置く（[PollCatchUp.initializeCursor]）。
     * 今の受信 topic のカーソルが既にあれば残す。受信を閉じたあとは、受信 topic が無いもの
     * （[pollReceiveTopicUnlessClosed]）として何もせず null を返す。
     */
    internal suspend fun initializePollCursor(context: Context): PollCursor? =
        pollCatchUp(context.applicationContext).initializeCursor()

    /**
     * カーソルを消す（取りに行ける設定が無くなったとき（FCM の購読をやめたときを含む）、すべての情報の消去。
     * [PollCatchUp.clearCursor]）。受信を閉じたあとも消す。消せなかったときは例外をそのまま投げる。
     */
    internal suspend fun clearPollCursor(context: Context) {
        pollCatchUp(context.applicationContext).clearCursor()
    }

    /**
     * 登録などタイムライン処理の外で生じたエラーをタイムラインへ反映する（§10.1）。通知では知らせない。
     * 画面回転などで同じエラーが連続して積まれないよう、抑止は受信中核と同じ窓
     * （[to.sava.peranta.timeline.TimelineFeed.appendError]）に委ねる。
     * 受信を閉じたあと（[close]）は、消した履歴へ書き戻さないよう何もしない。
     */
    suspend fun reportError(context: Context, message: String) {
        if (closed) return
        PerantaSend.timelineFeed.appendError(ErrorKind.OTHER, message, nowEpochMillis())
    }

    /**
     * 保持中の受信パイプラインを返し、無ければ [config] で組んで履歴を読み込む。[mutex] の中で呼ぶ。
     * 受信を閉じたあと（[close]）は組まずに null を返す。
     */
    private suspend fun pipelineLocked(
        appContext: Context,
        config: PerantaConfig,
    ): ReceivePipeline? {
        if (closed) return null
        pipeline?.let { return it }
        val presenter = AndroidNotificationPresenter(appContext)
        // 通知操作は実行時点の NLS 接続で選び、設定更新（mute/unmute）は接続に依らず常に反映する（§3.4/§7）。
        // NLS の許可・切断や設定変更が後から起きても、コマンドごとに実態を問い直して振る舞う。
        // 他アプリの通知への操作は、送信済みタイムラインに転送実績がある通知だけに限る（§3.4）。
        val commandExecutor = RoutingCommandExecutor(
            isNlsConnected = { PerantaNotificationListenerService.activeInstance != null },
            isForwardingIntended = { androidConfigRepository(appContext).load().sendEnabled },
            items = { PerantaSend.timelineFeed.items.value },
            notificationOps = AndroidNotificationOps(appContext),
            localDismiss = LocalDismissCommandExecutor(
                items = { PerantaSend.timelineFeed.items.value },
                dismissLocal = { payloadId -> presenter.cancel(payloadId) },
            ),
        )
        val cipher = config.messageCipher()
        val created = ReceivePipeline(
            ntfy = null,
            cipher = cipher,
            feed = PerantaSend.timelineFeed,
            deviceId = androidConfigRepository(appContext).ensureDeviceId(),
            commandExecutor = commandExecutor,
            persistSensitiveHistory = config.persistSensitiveHistory,
            onItemAppended = { item -> onAppended(appContext, presenter, item) },
            onItemUpdated = { previous, updated -> onUpdated(appContext, presenter, previous, updated) },
            // 受信テストのマーカー（§10.5）は、どの経路から渡っても復号の前に捨てる。到達として数えるのは
            // UnifiedPush の受け口（ここへ渡す前に横取りする）だけで、ここでは数えない。受信テストは ntfy アプリ経由の
            // 配送を確かめるもので、FCM 経由で取りに行ったマーカーで合格にしないため。
            interceptRawMessage = { rawMessage -> rawMessage.startsWith(SELF_TEST_MARKER_PREFIX) },
            commandAcknowledger = publishingCommandAcknowledger(cipher, KtorNtfyClient(config, httpClient)),
            onCommandAck = { ack -> ackTracker(appContext).onAck(ack) },
            // プロセスがよく止められるため、重複排除キーを再起動をまたいで覚えておく（§3.4）。
            seenIdStore = FileSeenIdStore(seenIdFileIn(appContext.filesDir)),
        )
        created.loadHistory()
        pipeline = created
        pipelineConfigKey = config.copy(deviceId = androidConfigRepository(appContext).ensureDeviceId()).toPipelineKey()
        return created
    }

    /** 受信したアイテムを、設定が通知で知らせるものに限って OS 通知として表示する（§3.2）。 */
    private fun onAppended(context: Context, presenter: AndroidNotificationPresenter, item: TimelineItem) {
        // 受信は自端末が動いている証。受信専用の端末は転送の契機を持たず、control topic の
        // 保持期間を過ぎると presence が消えてロスターから落ちる（§3.5）。
        requestPresenceReannounce(context)
        if (!androidConfigRepository(context).load().notifiesOnReceive(item)) return
        notificationDisplayFor(item)?.let { presenter.show(it) }
    }

    /**
     * 改版で [previous] から [updated] へ差し替わった受信通知を表示へ反映する（§4.3.1）。
     * 表示中のミラー通知だけを、音を鳴らさずに出し直す（[AndroidNotificationPresenter.refresh]）。
     * 通知で知らせない設定のときは何もしない。
     *
     * 表示内容が変わったときは、この呼び出しの中で出し直す。UnifiedPush・FCM に起こされた受信枠（§3.2）の中で
     * 済ませるためで、載せ済みの画像・送信者アイコンは取得済みのものだけを通信せずに引き継ぐ。
     * この出し直しに失敗しても、後から届いた画像の取得は続ける。
     * 後から届いた画像と送信者アイコンは裏で取得する（[refreshWithFetchedImages]）。
     */
    private fun onUpdated(
        context: Context,
        presenter: AndroidNotificationPresenter,
        previous: TimelineItem,
        updated: TimelineItem,
    ) {
        val config = androidConfigRepository(context).load()
        if (!config.notifiesOnReceive(updated)) return
        val refresh = revisionRefreshFor(previous, updated) ?: return
        if (refresh.redisplay) redisplayWithCachedImages(context, config, presenter, updated)
        if (refresh.image == null && refresh.senderIcon == null) return
        commandScope.launch { refreshWithFetchedImages(context, presenter, updated.id, refresh) }
    }

    /**
     * [item] の内容で表示中のミラー通知を出し直す。画像・送信者アイコンは取得済みのものだけを載せる。
     * 失敗してもログに残すだけにし、呼び出し元の処理を止めない。
     */
    private fun redisplayWithCachedImages(
        context: Context,
        config: PerantaConfig,
        presenter: AndroidNotificationPresenter,
        item: TimelineItem,
    ) {
        if (item !is ReceivedNotification) return
        try {
            val display = notificationDisplayFor(item) ?: return
            val image = item.payload.notificationImage()
                ?.let { AndroidAttachmentReceive.cachedNotificationImage(context, config, it) }
            val senderIcon = item.payload.senderIcon()
                ?.let { AndroidAttachmentReceive.cachedNotificationImage(context, config, it) }
            presenter.refresh(display, image, senderIcon)
        } catch (error: Exception) {
            log.w { "failed to redisplay revised notification (${error::class.simpleName})" }
        }
    }

    /**
     * 改版で載った画像・送信者アイコン（[refresh]）を取得し、表示中のミラー通知へ差し込む（§4.3.1）。
     * 本文画像は自動表示が OFF なら取得しない。取得が終わった時点のタイムラインのアイテムで組み、
     * その間にさらに改版が届いて載せるべきものが変わっていたら何もしない（古い改版の結果で上書きしない）。
     */
    private suspend fun refreshWithFetchedImages(
        context: Context,
        presenter: AndroidNotificationPresenter,
        itemId: String,
        refresh: RevisionRefresh,
    ) {
        try {
            val config = androidConfigRepository(context).load()
            val image = refresh.image
                ?.let { AndroidAttachmentReceive.notificationImage(context, config, it, AutoFetchRole.DISPLAY_IMAGE) }
            val senderIcon = refresh.senderIcon
                ?.let { AndroidAttachmentReceive.notificationImage(context, config, it, AutoFetchRole.SENDER_ICON) }
            if (image == null && senderIcon == null) return
            val current = currentNotification(itemId) ?: return
            if (!isRevisionImagesCurrent(refresh, current)) {
                log.d { "notification image refresh skipped (superseded) id=$itemId" }
                return
            }
            val display = notificationDisplayFor(current) ?: return
            presenter.refresh(display, image, senderIcon)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            // 例外そのものは流さない。ktor の例外メッセージには blob の取得先 URL（＝ホスト）が載る（§11）。
            log.w { "failed to refresh notification images (${error::class.simpleName})" }
        }
    }

    /** タイムラインに載っている [itemId] の受信通知。無ければ null。 */
    private fun currentNotification(itemId: String): ReceivedNotification? =
        PerantaSend.timelineFeed.items.value.asSequence()
            .filterIsInstance<ReceivedNotification>()
            .firstOrNull { it.id == itemId }

    /**
     * UnifiedPush で受け取った Envelope 文字列を受信イベントに包む。UnifiedPush は ntfy のメッセージ id と時刻を
     * 運ばないため、id は空とし、時刻には受け取った時刻 [receivedAtEpochMillis] を [NtfyEvent.time] と同じ UNIX 秒で入れる。
     */
    private fun eventFor(rawMessage: String, receivedAtEpochMillis: Long): NtfyEvent = NtfyEvent(
        id = "",
        time = receivedAtEpochMillis.milliseconds.inWholeSeconds,
        topic = EVENT_TOPIC_LABEL,
        message = rawMessage,
    )

    /**
     * [route] から [receivedAtEpochMillis] に受信処理へ渡したメッセージの結果 [outcome] を、受信経路の計測として
     * 記録する（§3.2「受信経路の計測」）。受信処理の排他の中で呼び、受信処理の順に記録する。取りに行ける設定が無い
     * 端末（[config]、[deliveryRecordingEnabled]）では記録しない。記録の失敗はログに残して続ける。
     */
    private suspend fun recordReceived(
        appContext: Context,
        config: PerantaConfig,
        route: DeliveryRoute,
        receivedAtEpochMillis: Long,
        outcome: ReceiveOutcome,
    ) {
        if (!deliveryRecordingEnabled(closed, config)) return
        PerantaDeliveryRecords.record(appContext, receivedMessageRecordOf(route, receivedAtEpochMillis, outcome))
    }

    /**
     * タイムライン UI 用の操作束を作る（§10.1、[TimelineOperations.timelineActions]）。
     * 「送信元の通知を消す」では表示済みのミラー通知も取り下げる。
     */
    fun timelineActions(context: Context): TimelineActions {
        val appContext = context.applicationContext
        val operations = timelineOperations(appContext)
        return operations.timelineActions(operations.appFilterController(androidConfigRepository(appContext)))
    }

    /**
     * 受信専用端末のアプリフィルタ画面（§10.4-1）向けコントローラを組む（[TimelineOperations.appFilterController]）。
     * ローカルミラー（filterRules）は自端末の設定へ反映する。
     */
    fun appFilterController(context: Context): AppFilterController {
        val appContext = context.applicationContext
        return timelineOperations(appContext).appFilterController(androidConfigRepository(appContext))
    }

    /**
     * 受信アイテムへの操作（[TimelineOperations]）を組む。[CommandSender] は送るたびに設定を読み直して組む
     * （[commandSender]）。sourceDismissed のマークとタイムラインからの非表示は、保持中のパイプラインへ
     * 依頼し、パイプライン未生成なら何もしない（[heldPipeline]）。
     * ミラー通知を取り下げる presenter は、コンストラクタがチャネル作成の binder 呼び出しを出すため、
     * 画面の組み立てと同じスレッドで呼ばれる操作束の生成時には作らず、取り下げのたびに作る。
     */
    private fun timelineOperations(appContext: Context): TimelineOperations = TimelineOperations(
        scope = commandScope,
        items = { PerantaSend.timelineFeed.items.value },
        commandSender = { commandSender(appContext) },
        markSourceDismissed = { notificationKey -> heldPipeline()?.markSourceDismissed(notificationKey) },
        hideFromTimeline = { itemId -> heldPipeline()?.hideFromTimeline(itemId) },
        withdrawDisplay = { payloadId -> AndroidNotificationPresenter(appContext).cancel(payloadId) },
    )

    /** 参加端末一覧ドロップダウンの取得口を組む（§3.5）。control topic か共有鍵が無ければ null。 */
    fun rosterUi(context: Context): RosterUi? {
        val appContext = context.applicationContext
        val repo = androidConfigRepository(appContext)
        val config = repo.load()
        if (config.controlTopic == null || !config.hasSharedKey) return null
        return RosterUi(
            selfDeviceId = repo.ensureDeviceId(),
            fetch = {
                val fresh = androidConfigRepository(appContext).load()
                val controlTopic = fresh.controlTopic
                if (controlTopic == null || !fresh.hasSharedKey) {
                    RosterFetchResult.FetchFailed
                } else {
                    RosterStore(KtorNtfyClient(fresh, httpClient), fresh.messageCipher(), controlTopic).fetch()
                }
            },
        )
    }

    /**
     * 既読同期（§3.4）の dismiss を全端末へ送り、自端末のタイムラインにもマークを反映する
     * （[TimelineOperations.dismissSource]）。ミラー通知の「送信元の通知を消す」と払いのけ
     * （[NotificationDismissReceiver]）が使う。
     *
     * 先に受信パイプラインを用意して履歴の読み込みを済ませ（[preparePipeline]）、それから応答を求める相手
     * （元通知を転送した端末）をタイムラインから引く。プロセスが無い状態から起こされたときも、
     * 履歴から転送元を引いて応答を求め、自端末のタイムラインにマークを反映する。受信パイプラインは受信処理と
     * 同じ排他の中で用意し、受信処理は応答の publish（§3.4）など通信をまたいで排他を握ることがあるため、
     * dismiss の送信がその終わりを待つことがある。
     * 用意に失敗しても dismiss は送る。そのときは転送元が引けなければ応答を求めず、マークも反映しない。
     */
    suspend fun dismissSourceNotification(context: Context, notificationKey: String) {
        val appContext = context.applicationContext
        try {
            preparePipeline(appContext)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to prepare receive pipeline for dismiss (${error::class.simpleName})" }
        }
        timelineOperations(appContext).dismissSource(notificationKey)
    }

    /**
     * 受信パイプラインを保持していなければ、受信設定が揃っているときだけ組んで履歴を読み込む。
     * 受信処理と同じ排他（[mutex]）の中で行うため、進行中の受信処理の終わりを待つことがある。
     */
    private suspend fun preparePipeline(appContext: Context) {
        mutex.withLock {
            if (pipeline != null) return
            val config = androidConfigRepository(appContext).load()
            if (!config.isReadyForUnifiedPushReceive) return
            pipelineLocked(appContext, config)
        }
    }

    /** 保持中の受信パイプライン。パイプライン未生成（未 prime）なら null。 */
    private suspend fun heldPipeline(): ReceivePipeline? = mutex.withLock { pipeline }

    /**
     * 受信端末から送信元の端末へコマンドを送るための [CommandSender] を組む。
     * 送信に必要な設定（トークン・配送先解決）が揃っていなければ null。
     */
    private fun commandSender(appContext: Context): CommandSender? {
        val repo = androidConfigRepository(appContext)
        val config = repo.loadWithDeviceId()
        if (!config.isReadyForSend) {
            log.w { "not ready to send; cannot send command" }
            return null
        }
        val cipher = config.messageCipher()
        val ntfy = KtorNtfyClient(config, httpClient)
        return CommandSender(
            config,
            cipher,
            ntfy,
            SendPipeline(cipher, ntfy, PerantaSend.timelineFeed),
            ackTracker(appContext),
        )
    }

    /** プロセス内で共有する応答待ち（[ackTracker]）を返す。初回に作る。 */
    private fun ackTracker(appContext: Context): CommandAckTracker =
        ackTracker ?: synchronized(this) {
            ackTracker ?: CommandAckTracker(
                scope = commandScope,
                onProblem = { kind, message -> reportCommandProblem(appContext, kind, message) },
                history = { topic, sinceEpochMillis ->
                    val config = androidConfigRepository(appContext).load()
                    ntfyCommandAckHistory(KtorNtfyClient(config, httpClient), config.messageCipher())(topic, sinceEpochMillis)
                },
            ).also { ackTracker = it }
        }

    /**
     * プロセス内で共有する取得（[pollCatchUp]）を返す。初回に作る（§3.2「FCM 経由」）。
     * 取得のたびに最新の設定（ホスト・トークン）で ntfy クライアントを組み、受信 topic も設定から引き直す
     * （[pollReceiveGate]。受信を閉じたあとは null）。カーソルは [SharedPreferencesPollCursorStore] に置く。
     * 受け取ったメッセージは、取りに行くたびに経路を添えた渡し先（[catchUp]）で受信処理へ渡す。
     */
    private fun pollCatchUp(appContext: Context): PollCatchUp =
        pollCatchUp ?: synchronized(this) {
            pollCatchUp ?: PollCatchUp(
                fetchHistory = { topic, since ->
                    KtorNtfyClient(androidConfigRepository(appContext).load(), httpClient).fetchHistory(topic, since)
                },
                cursorStore = SharedPreferencesPollCursorStore(appContext),
                receiveTopic = { pollReceiveTopicUnlessClosed(closed, androidConfigRepository(appContext).load()) },
                handleEvent = { event -> handlePolledEvent(appContext, event, DeliveryRoute.FCM) },
            ).also { pollCatchUp = it }
        }

    /**
     * 取りに行って受け取ったイベント 1 件を受信処理へ渡す（[PollCatchUp] の渡し先）。受信処理の排他の中で行う。
     * 受信を閉じたあと・受信設定が足りずパイプラインを組めないときは、渡し終えた扱いにしないよう例外を投げる。
     * 処理の結果は、取りに行った経路 [route] とともに受信経路の計測として記録する（[recordReceived]、
     * §3.2「受信経路の計測」）。
     */
    private suspend fun handlePolledEvent(appContext: Context, event: NtfyEvent, route: DeliveryRoute): ReceiveOutcome =
        mutex.withLock {
            val config = androidConfigRepository(appContext).load()
            val held = pollDeliveryPipelineLocked(appContext, config)
            val receivedAt = nowEpochMillis()
            held.handleEvent(event)
                .also { outcome -> recordReceived(appContext, config, route, receivedAt, outcome) }
        }

    /**
     * 取りに行ったメッセージを渡す受信パイプラインを返し、無ければ [config] で組む。[mutex] の中で呼ぶ。渡せない
     * （[pollDeliveryBlocker]）ときは、渡し終えた扱いにしないよう例外を投げる。
     */
    private suspend fun pollDeliveryPipelineLocked(appContext: Context, config: PerantaConfig): ReceivePipeline {
        pollDeliveryBlocker(closed, config)?.let { reason -> throw IllegalStateException(reason) }
        return checkNotNull(pipelineLocked(appContext, config)) { "receive closed" }
    }

    /**
     * 送ったコマンドへの応答が無い・失敗したこと（§3.4）を、受信エラーと同じ経路（タイムライン＋OS 通知）で知らせる。
     * 受信設定が揃っていない端末では受信パイプラインを組めないため、タイムラインへの記録だけにする。
     * 受信を閉じたあと（[close]）は何もしない。
     */
    private suspend fun reportCommandProblem(appContext: Context, kind: ErrorKind, message: String) {
        val config = androidConfigRepository(appContext).load()
        if (!config.isReadyForUnifiedPushReceive) {
            reportError(appContext, message)
            return
        }
        mutex.withLock { pipelineLocked(appContext, config)?.reportError(kind, message) }
    }

    /** UnifiedPush メッセージ処理をエラーで落とさないためのラッパ。例外はログに残す。 */
    suspend fun handleEnvelopeCatching(context: Context, rawMessage: String) {
        try {
            handleEnvelope(context, rawMessage)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            // 例外そのものは流さない。ktor の例外メッセージには接続先 URL（＝完全な topic）が載る（§11）。
            log.w { "failed to handle incoming unifiedpush message (${error::class.simpleName})" }
        }
    }
}
