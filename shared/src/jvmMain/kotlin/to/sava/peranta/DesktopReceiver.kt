package to.sava.peranta

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import co.touchlab.kermit.Logger
import com.russhwolf.settings.PreferencesSettings
import com.russhwolf.settings.Settings
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.sava.peranta.blob.AttachmentCache
import to.sava.peranta.blob.AutoFetchRole
import to.sava.peranta.blob.BlobTransport
import to.sava.peranta.blob.FullTextCache
import to.sava.peranta.blob.KtorBlobTransport
import to.sava.peranta.blob.decodeImageWithinPixelLimit
import to.sava.peranta.blob.primeCachedAttachments
import to.sava.peranta.blob.shouldAutoFetch
import to.sava.peranta.blob.shouldDecodeThumbnail
import to.sava.peranta.config.ConfigRepository
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.config.isDevMode
import to.sava.peranta.config.messageCipher
import to.sava.peranta.config.notifiesOnReceive
import to.sava.peranta.config.requireKeyId
import to.sava.peranta.config.sharedKeyBytes
import to.sava.peranta.config.timelineRetentionMaxAgeMillis
import to.sava.peranta.config.withDevOverrides
import to.sava.peranta.model.AttachmentRef
import to.sava.peranta.model.NotificationPayload
import to.sava.peranta.model.Payload
import to.sava.peranta.model.SwipeBehavior
import to.sava.peranta.model.notificationKeyOrNull
import to.sava.peranta.model.swipeBehaviorOrDefault
import to.sava.peranta.model.nowEpochMillis
import to.sava.peranta.net.KtorNtfyClient
import to.sava.peranta.net.SelfTestProbe
import to.sava.peranta.net.SelfTestStatus
import to.sava.peranta.net.createNtfyHttpClient
import to.sava.peranta.net.isNtfyTopicName
import to.sava.peranta.pairing.SettingsController
import to.sava.peranta.platform.JvmPaths
import to.sava.peranta.platform.ioDispatcher
import to.sava.peranta.receive.LocalDismissCommandExecutor
import to.sava.peranta.receive.ReceivePipeline
import to.sava.peranta.receive.TimelineOperations
import to.sava.peranta.receive.publishingCommandAcknowledger
import to.sava.peranta.receive.revisionRefreshFor
import to.sava.peranta.send.CommandAckTracker
import to.sava.peranta.send.CommandSender
import to.sava.peranta.send.SendPipeline
import to.sava.peranta.send.ntfyCommandAckHistory
import to.sava.peranta.roster.PresenceAnnouncer
import to.sava.peranta.roster.RosterStore
import to.sava.peranta.roster.publishPresence
import to.sava.peranta.timeline.ErrorKind
import to.sava.peranta.timeline.JsonlTimelineStore
import to.sava.peranta.timeline.ReceivedNotification
import to.sava.peranta.timeline.TimelineFeed
import to.sava.peranta.timeline.TimelineItem
import to.sava.peranta.timeline.defaultTimelineFile
import to.sava.peranta.timeline.isRemovedFromTimeline
import to.sava.peranta.toast.ReceivedNotificationToast
import to.sava.peranta.toast.ToastResult
import to.sava.peranta.toast.Toaster
import to.sava.peranta.toast.isActionStillOffered
import to.sava.peranta.toast.toastContentFor
import to.sava.peranta.ui.ATTACHMENT_DOWNLOAD_FAILED_MESSAGE
import to.sava.peranta.ui.AppFilterController
import to.sava.peranta.ui.AttachmentDownloadStates
import to.sava.peranta.ui.AttachmentUi
import to.sava.peranta.ui.FullTextUi
import to.sava.peranta.ui.findAttachmentRef
import to.sava.peranta.ui.notificationImage
import to.sava.peranta.ui.senderIcon
import to.sava.peranta.ui.MessageComposerUi
import to.sava.peranta.ui.TimelineActions
import to.sava.peranta.ui.shell.RosterUi
import to.sava.peranta.window.WindowGeometryStore
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.util.prefs.Preferences

/**
 * [repository] の永続化状態から Desktop 実行に必要な項目を補って設定を組み立てる。
 * [devMode] が真のときだけ開発用オーバーライド（[withDevOverrides]）を適用し、
 * 偽のとき（配布物）はオーバーライドを一切適用せず TLS を常に有効化する（§16）。
 * 端末名があれば安定 deviceId を確定し、受信 topic 未設定なら topic を採番・永続化する。
 */
private fun enrichConfig(repository: ConfigRepository, devMode: Boolean): PerantaConfig {
    val config = if (devMode) repository.load().withDevOverrides() else repository.load()
    val deviceName = config.deviceName ?: return config
    val deviceId = repository.ensureDeviceId()
    val topic = config.receiveTopic?.takeIf(::isNtfyTopicName) ?: repository.ensureReceiveTopic(deviceName)
    return config.copy(deviceId = deviceId, receiveTopic = topic)
}

/**
 * Desktop 用の [ConfigRepository] を生成する。
 * 配布物（devMode 偽）では TLS を常に有効へ強制し、devMode では保存値（既定は有効）を尊重する（§16）。
 */
private fun desktopConfigRepository(settings: Settings, devMode: Boolean): ConfigRepository =
    ConfigRepository(settings, forceTls = !devMode)

/**
 * Desktop の設定を置く Preferences ノードのパス（§11）。
 * `Preferences.userRoot()` 直下はこの JVM で動く全アプリが共有するため、
 * キー名の衝突を避けて専用ノードに分ける。
 */
private const val SETTINGS_NODE_PATH: String = "to/sava/peranta"

/** Desktop の設定ストア。 */
fun desktopSettings(): Settings = PreferencesSettings(Preferences.userRoot().node(SETTINGS_NODE_PATH))

/**
 * Desktop の設定を settings から読む。[enrichConfig] に委譲する薄いエントリポイント。
 */
fun loadDesktopConfig(
    settings: Settings = desktopSettings(),
    devMode: Boolean = isDevMode(),
): PerantaConfig = enrichConfig(desktopConfigRepository(settings, devMode), devMode)

/**
 * Desktop 起動時の設定読み込みと、設定画面コントローラを同一の settings 実体から作る。
 * これにより desktopApp 側は multiplatform-settings の型に依存せず設定 UI を配線できる。
 */
class DesktopSettings(
    settings: Settings = desktopSettings(),
    val devMode: Boolean = isDevMode(),
) {
    /** 設定ストアに紐づくリポジトリ。設定画面・アプリフィルタ画面の永続化で共有する。 */
    val repository: ConfigRepository = desktopConfigRepository(settings, devMode)

    /** ウィンドウの見え方の記憶（§11）。設定と同じストアに保存する。 */
    val windowGeometry: WindowGeometryStore = WindowGeometryStore(settings)

    /** 起動時に一度だけ読み込んだ設定。初期表示の判定に使う。 */
    val config: PerantaConfig = enrichConfig(repository, devMode)
    val controller: SettingsController = SettingsController(repository)

    /** 現在の永続化状態から enrichment 済みの設定を読み直す（設定変更の自動反映に使う）。 */
    fun reloadConfig(): PerantaConfig = enrichConfig(repository, devMode)
}

/** 稼働中の Desktop 受信機が公開する自己疎通テストの操作口（§10.5）。 */
interface DesktopSelfTest {
    /** プローブの現在状態。動作チェックの項目描画がこれを読む。 */
    val selfTestStatus: StateFlow<SelfTestStatus>

    /** テストを非同期で開始する（実行中は何もしない）。 */
    fun startSelfTest()
}

/**
 * Desktop 受信の中核を組み立てる。設定が揃っている（[PerantaConfig.isReadyForReceive]）
 * 前提で生成すること。受信通知はトーストにも表示する（[toaster]）。
 * [repository] はアプリフィルタ画面（§10.4-1）のローカルミラー永続化と共有する設定リポジトリ。
 * [feed] はタイムライン、[newBlobTransport] は添付の blob を取得する転送の組み立て、[attachmentsDir] は
 * 復号済み添付の置き場、[dispatcher] は受信（[run]）・トースト・添付の取得などの処理を動かすディスパッチャ。
 * [openFile] と [chooseSaveDestination] は添付を開く・保存するときの OS への受け渡し（[DesktopAttachmentActions]）。
 * 公開の生成口は、アプリデータの領域（[JvmPaths]）・ntfy・IO ディスパッチャ・OS の既定アプリと保存ダイアログを使う。
 */
class DesktopReceiver internal constructor(
    val config: PerantaConfig,
    private val repository: ConfigRepository,
    private val toaster: Toaster,
    private val onToastClicked: (itemId: String) -> Unit,
    private val onToastReplyRequested: (itemId: String, actionIndex: Int) -> Unit,
    private val log: Logger,
    private val feed: TimelineFeed,
    newBlobTransport: (HttpClient) -> BlobTransport,
    attachmentsDir: File,
    private val dispatcher: CoroutineDispatcher,
    openFile: (file: File) -> Unit,
    chooseSaveDestination: (suggestedName: String) -> File?,
) : DesktopSelfTest {

    constructor(
        config: PerantaConfig,
        repository: ConfigRepository,
        toaster: Toaster,
        onToastClicked: (itemId: String) -> Unit = {},
        onToastReplyRequested: (itemId: String, actionIndex: Int) -> Unit = { _, _ -> },
        log: Logger = Logger.withTag("DesktopReceiver"),
    ) : this(
        config = config,
        repository = repository,
        toaster = toaster,
        onToastClicked = onToastClicked,
        onToastReplyRequested = onToastReplyRequested,
        log = log,
        feed = TimelineFeed(JsonlTimelineStore(defaultTimelineFile())),
        newBlobTransport = { httpClient -> KtorBlobTransport(config, httpClient) },
        attachmentsDir = JvmPaths.attachmentsDir,
        dispatcher = ioDispatcher,
        openFile = ::openWithDesktop,
        chooseSaveDestination = ::chooseSaveDestinationWithDialog,
    )

    private val httpClient = createNtfyHttpClient()
    private val cipher = config.messageCipher()
    private val ntfy = KtorNtfyClient(config, httpClient, Logger.withTag("NtfyClient"))
    private val toastJob = SupervisorJob()
    private val toastScope = CoroutineScope(toastJob + dispatcher)
    private val sendPipeline = SendPipeline(cipher, ntfy, feed)

    // 送ったコマンドへの応答が無い・失敗したこと（§3.4）は受信エラーと同じ経路でタイムラインとトーストへ出す。
    private val ackTracker = CommandAckTracker(
        scope = toastScope,
        onProblem = ::reportCommandProblem,
        withdrawProblem = ::withdrawCommandProblem,
        history = ntfyCommandAckHistory(ntfy, cipher),
    )
    private val commandSender = CommandSender(config, cipher, ntfy, sendPipeline, ackTracker)
    private val composer by lazy { DesktopComposer(config, httpClient, cipher, ntfy, sendPipeline, toastScope) }
    private val presenceAnnouncer = PresenceAnnouncer(
        scope = toastScope,
        source = {
            desktopPresenceSource(config) { controlTopic, presence ->
                publishPresence(cipher, ntfy, controlTopic, presence)
            }
        },
        log = log,
    )
    private val selfTestProbe = SelfTestProbe()

    private val attachmentCache = AttachmentCache(
        transport = newBlobTransport(httpClient),
        sharedKey = config.sharedKeyBytes(),
        keyId = config.requireKeyId(),
        baseDir = attachmentsDir,
    )
    private val attachmentStates = AttachmentDownloadStates()

    /**
     * blobId ごとの進行中の取得（[DownloadRun]）。Compose UI スレッドと取得のコルーチンの双方から触るため、
     * 起動・利用者が求めた印・取り外しと、それに伴う状態の書き込みは [downloadLock] の中で行う。
     */
    private val downloadRuns = HashMap<String, DownloadRun>()
    private val downloadLock = Any()

    private val attachmentActions = DesktopAttachmentActions(
        scope = toastScope,
        refFor = { blobId -> findAttachmentRef(currentItems(), blobId) },
        cachedFileFor = attachmentCache::cachedFile,
        openFile = openFile,
        chooseSaveDestination = chooseSaveDestination,
        reportError = ::recordAttachmentError,
        log = log,
    )

    private val fullTextCache = FullTextCache(log)

    // 受信専用端末では dismiss のみ意味を持つ executor を注入する。他 command 種別は no-op（§3.4）。
    private val dismissExecutor = LocalDismissCommandExecutor(
        items = ::currentItems,
        dismissLocal = { payloadId -> toaster.close(payloadId) },
    )
    private val pipeline = ReceivePipeline(
        ntfy = ntfy,
        cipher = cipher,
        feed = feed,
        deviceId = config.deviceId!!,
        commandExecutor = dismissExecutor,
        persistSensitiveHistory = config.persistSensitiveHistory,
        onItemAppended = ::handleAppended,
        onItemUpdated = ::handleUpdated,
        interceptRawMessage = selfTestProbe::consumeMarker,
        commandAcknowledger = publishingCommandAcknowledger(cipher, ntfy),
        onCommandAck = ackTracker::onAck,
    )
    private val operations = TimelineOperations(
        scope = toastScope,
        items = ::currentItems,
        commandSender = { commandSender },
        markSourceDismissed = pipeline::markSourceDismissed,
        hideFromTimeline = pipeline::hideFromTimeline,
        withdrawDisplay = toaster::close,
    )

    /** UI が購読するタイムライン。 */
    val items: StateFlow<List<TimelineItem>> = pipeline.items

    override val selfTestStatus: StateFlow<SelfTestStatus> get() = selfTestProbe.status

    override fun startSelfTest() {
        toastScope.launch { selfTestProbe.run(ntfy, config.receiveTopic!!) }
    }

    private fun currentItems(): List<TimelineItem> = pipeline.items.value

    private suspend fun reportCommandProblem(kind: ErrorKind, message: String): String? =
        pipeline.reportError(kind, message)

    /** [reportCommandProblem] で載せた [itemId] を、タイムラインとトーストの両方から取り下げる（§3.4）。 */
    internal suspend fun withdrawCommandProblem(itemId: String) {
        feed.withdrawError(itemId)
        toaster.close(itemId)
    }

    /**
     * 起動時剪定と presence 告知を行い、受信 topic の購読を開始する。キャンセルまで戻らない。
     * 本体は [dispatcher] の上で動かす。呼び出し元（Compose の UI スレッド）が止まっても、受信・他端末からの
     * コマンドの実行と応答・履歴の保存を続けるため（§3.3）。
     * キャンセルされたときは、本体が止まり切ってから戻る。
     */
    suspend fun run() {
        withContext(dispatcher) {
            try {
                feed.prune(now = nowEpochMillis(), maxAgeMillis = config.timelineRetentionMaxAgeMillis)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                log.w(error) { "timeline prune failed" }
            }
            try {
                attachmentCache.prune()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                log.w(error) { "attachment cache prune failed" }
            }
            presenceAnnouncer.announce()
            toastScope.launch { primeCachedAttachmentStates() }
            log.i { "starting desktop receiver for device=${config.deviceName}" }
            pipeline.start(config.receiveTopic!!)
        }
    }

    /**
     * タイムラインに現れた受信ファイルのうち、既にキャッシュ済みの添付を「取得済み」状態に反映する（§4.3）。
     * 履歴読み込み・新規受信の双方でカードを開く/保存できる状態にするため、items を購読して随時プライムする
     * （[primeCachedAttachments]）。
     */
    private suspend fun primeCachedAttachmentStates() {
        pipeline.items.collect { items ->
            primeCachedAttachments(attachmentStates, items, attachmentCache::cachedFile, ::decodeThumbnail)
        }
    }

    /**
     * タイムラインに載った新規アイテムを、設定が通知で知らせるものに限ってトースト表示へ回す
     * （受信処理はブロックしない）。
     */
    internal fun handleAppended(item: TimelineItem) {
        // 受信は自端末が動いている証。起動しっぱなしでは告知の機会が無く、control topic の
        // 保持期間を過ぎると presence が消えてロスターから落ちる（§3.5）。
        presenceAnnouncer.request()
        if (!config.notifiesOnReceive(item)) return
        toastScope.launch {
            if (item !is ReceivedNotification) {
                // 表示の前に取り下げられたエラーは出さない。
                if (currentItems().any { it.id == item.id && it.isRemovedFromTimeline() }) return@launch
                toastContentFor(item)?.let { showToast(item.id, it) }
                return@launch
            }
            // 表示は受信とは別のコルーチンで走るため、元通知の消去が先に処理されていることがある。
            // 消えた通知のトーストは、取り下げる相手がもういないので出さない（表示直前の現在の内容で判定する）。
            val current = currentNotification(item.id) ?: item
            val content = toastContentFor(current)?.withCachedImages(current) ?: return@launch
            showNotificationToast(item, content)
        }
    }

    /**
     * 改版で [previous] から [updated] へ差し替わった受信通知を表示へ反映する（§4.3.1）。
     * 表示内容が変わったときは、まだ表示中のトーストを取得済みの画像を添えて差し替える。後から届いた
     * 画像と送信者アイコンは取得し、まだ表示中のトーストへ差し込む。タイムラインのバブルは items の
     * 更新で自動的に追随する。通知で知らせない設定のときはトーストが無いため何もしない。
     */
    internal fun handleUpdated(previous: TimelineItem, updated: TimelineItem) {
        if (updated !is ReceivedNotification) return
        if (!config.notifiesOnReceive(updated)) return
        val refresh = revisionRefreshFor(previous, updated) ?: return
        toastScope.launch {
            if (refresh.redisplay) {
                toastContentFor(updated)?.withCachedImages(updated)?.let { toaster.update(it) }
            }
            if (refresh.image != null || refresh.senderIcon != null) updateToastImages(updated)
        }
    }

    /**
     * 通知に後から付いた画像・送信者アイコンを取得し、表示中のトーストへ差し込む（§4.3.1）。
     * どちらも取得できなければ何もしない。トーストが既に消えていれば [Toaster.update] が空振りする。
     * 差し替える内容は、取得が終わった時点のタイムライン上のアイテムから組む。
     */
    private suspend fun updateToastImages(item: ReceivedNotification) {
        val image = fetchThumbnail(item.payload.notificationImage(), AutoFetchRole.DISPLAY_IMAGE)
        val senderIcon = fetchThumbnail(item.payload.senderIcon(), AutoFetchRole.SENDER_ICON)
        if (image == null && senderIcon == null) return
        val current = currentNotification(item.id) ?: item
        toastContentFor(current)?.let { toaster.update(it.copy(image = image, senderIcon = senderIcon)) }
    }

    /**
     * [ref] のサムネイルを返す。取得済みならそれを、未取得なら [shouldAutoFetch] が許すときだけ
     * ダウンロードを起こす。参照が無い・自動取得の対象外・取得やデコードに失敗した場合は null。
     *
     * 待ちには上限を置く（[TOAST_IMAGE_WAIT_MILLIS]）。トーストは速報として先に出ており、
     * 取得が長引く間ここで待ち続けると差し込み以降の更新が止まる。待ちを打ち切っても
     * ダウンロード自体は続き、タイムラインの添付カードには反映される。
     */
    private suspend fun fetchThumbnail(ref: AttachmentRef?, role: AutoFetchRole): ImageBitmap? {
        if (ref == null) return null
        val state = attachmentStates.stateOf(ref.blobId)
        state?.thumbnail?.let { return it }
        val running = activeDownload(ref.blobId)
        val job = running ?: run {
            val autoFetch = shouldAutoFetch(
                ref = ref,
                role = role,
                autoDisplayImages = config.autoDisplayImages,
                now = nowEpochMillis(),
                alreadyFetched = state?.cached == true,
                transferStarted = state?.progress != null,
            )
            if (!autoFetch) return null
            startDownload(ref)
        }
        withTimeoutOrNull(TOAST_IMAGE_WAIT_MILLIS) { job.join() }
        return attachmentStates.stateOf(ref.blobId)?.thumbnail
    }

    /** 取得済みのサムネイルだけを添える。初回表示を待たせないため、ここではダウンロードを起こさない。 */
    private fun ReceivedNotificationToast.withCachedImages(item: ReceivedNotification): ReceivedNotificationToast {
        val image = item.payload.notificationImage()?.let { attachmentStates.stateOf(it.blobId)?.thumbnail }
        val senderIcon = item.payload.senderIcon()?.let { attachmentStates.stateOf(it.blobId)?.thumbnail }
        return copy(image = image, senderIcon = senderIcon)
    }

    /**
     * [itemId] のタイムライン上の現在のペイロード。トーストは表示したまま改版で差し替わることが
     * あるため（§3.1 の SMS の対応づけ等）、ボタン押下は表示時ではなく押された時点の内容で扱う。
     */
    private fun currentPayload(itemId: String): Payload? = currentNotification(itemId)?.payload

    private fun currentNotification(itemId: String): ReceivedNotification? =
        pipeline.items.value.asSequence()
            .filterIsInstance<ReceivedNotification>()
            .firstOrNull { it.id == itemId }

    private suspend fun showNotificationToast(item: ReceivedNotification, content: ReceivedNotificationToast) {
        when (val result = toaster.show(content)) {
            ToastResult.ButtonDismiss -> requestDismiss(currentPayload(item.id) ?: item.payload)
            ToastResult.ButtonOpen -> content.openUrl?.let { openUrlInBrowser(it) }
            ToastResult.Clicked -> {
                log.i { "toast clicked id=${item.id}" }
                onToastClicked(item.id)
            }

            ToastResult.Dismissed -> dismissSourceOnSwipe(currentPayload(item.id) ?: item.payload)

            is ToastResult.ButtonAction -> requestAction(item, content, result.index)

            else -> Unit
        }
    }

    /**
     * トーストのアクションボタン押下を発出元への発火（§3.4）にする。トーストは操作するまで残るため、
     * その間に元通知が差し替わってアクションの並びが変わることがある。位置だけで撃つと別の操作を
     * 起こしてしまうので、表示したときのラベルと押した時点のラベルが一致するときだけ送る。
     */
    private fun requestAction(item: ReceivedNotification, content: ReceivedNotificationToast, index: Int) {
        val action = content.actions.firstOrNull { it.index == index } ?: return
        val payload = (currentPayload(item.id) ?: item.payload) as? NotificationPayload ?: return
        if (!isActionStillOffered(payload, action)) {
            log.w { "toast action skipped (actions changed) id=${item.id} index=$index" }
            return
        }
        // 本文の入力が要るアクションはトーストの中では扱えないため、タイムラインの返信入力へ引き継ぐ。
        if (action.needsInput) {
            log.i { "toast reply requested id=${item.id} index=$index" }
            onToastReplyRequested(item.id, index)
            return
        }
        toastScope.launch {
            commandSender.invokeAction(payload.from, payload.notificationKey, index)
            log.i { "toast action invoked id=${item.id} index=$index" }
        }
    }

    /**
     * トーストを払いのけた（スワイプ・× ボタン）ときの扱いを、送信端末が載せた指示（§3.3 / §7）で
     * 決める。既定はこの端末の表示を引っ込めるだけで、指示があるときだけ既読同期も発火する。
     */
    private fun dismissSourceOnSwipe(payload: Payload) {
        if (payload.swipeBehaviorOrDefault() != SwipeBehavior.DISMISS_SOURCE) return
        requestDismiss(payload)
    }

    /**
     * 受信ファイル・受信メッセージ・エラーのトーストを表示し、クリックのみ前面化＋該当アイテムへの
     * スクロールへ配線する（§3.3）。「送信元の通知を消す」押下は送るべき既読同期コマンドを持たないため
     * 何もしない。
     */
    private suspend fun showToast(itemId: String, content: ReceivedNotificationToast) {
        if (toaster.show(content) == ToastResult.Clicked) {
            log.i { "toast clicked id=$itemId" }
            onToastClicked(itemId)
        }
    }

    /** トーストの「開く」ボタン押下で本文中の URL を既定ブラウザで開く（受信端末ローカル、§3.3）。 */
    private fun openUrlInBrowser(url: String) {
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            log.w { "Desktop browse not supported" }
            return
        }
        try {
            Desktop.getDesktop().browse(URI(url))
        } catch (error: Exception) {
            log.w(error) { "failed to open url from toast" }
        }
    }

    /**
     * トーストの「送信元の通知を消す」押下・払いのけで、既読同期（§3.4）の dismiss を全端末へ送り、
     * 自端末のタイムラインにもマークを反映する（[TimelineOperations.dismissSource]）。応答はトーストの送信元に求める。
     * 元通知に紐づかない（notificationKey を持たない）アイテムは取り下げ対象にならないためログのみとする。
     * 失敗はログに残す。
     */
    private fun requestDismiss(payload: Payload) {
        val notificationKey = payload.notificationKeyOrNull() ?: run {
            log.i { "dismiss ignored (no notification key) payload=${payload.id}" }
            return
        }
        toastScope.launch {
            try {
                operations.dismissSource(notificationKey, sourceDeviceId = payload.from)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                // 例外そのものは流さない。ktor の例外メッセージには接続先 URL（＝完全な topic）が載る（§11）。
                log.w { "failed to dismiss source notification (${error::class.simpleName})" }
            }
        }
    }

    /**
     * タイムライン UI 用の操作束を作る（§10.1、[TimelineOperations.timelineActions]）。
     * 「送信元の通知を消す」では表示済みトーストも取り下げる。
     */
    fun timelineActions(): TimelineActions = operations.timelineActions(appFilterController())

    /**
     * 受信専用端末のアプリフィルタ画面（§10.4-1）向けコントローラを組む（[TimelineOperations.appFilterController]）。
     * ローカルミラー（filterRules）は [repository] へ反映する。
     */
    fun appFilterController(): AppFilterController = operations.appFilterController(repository)

    /**
     * composer からの送信操作束を組む（§10.1）。送信設定が揃っていなければ null（composer 非表示）。
     * ファイル添付束は blob topic が設定されているときのみ付く。ステージ済みファイルは [composer] とともに
     * 保持され、受信機の再生成（設定変更）で消える。
     */
    fun composerUi(): MessageComposerUi? = if (config.isReadyForSend) composer.ui() else null

    /** 参加端末一覧ドロップダウンの取得口を組む（§3.5）。control topic 未設定なら null。 */
    fun rosterUi(): RosterUi? {
        val controlTopic = config.controlTopic ?: return null
        return RosterUi(
            selfDeviceId = config.deviceId,
            fetch = { RosterStore(ntfy, cipher, controlTopic).fetch() },
        )
    }

    /**
     * タイムラインの添付カード用の操作束を作る（§4.3）。ダウンロード・キャンセル・開く・保存を配線し、
     * 進捗は [attachmentStates] を通じて画面へ公開する。画像の自動表示可否は設定の
     * [to.sava.peranta.config.PerantaConfig.autoDisplayImages] をそのまま渡す。
     * ボタンからの取得（[requestDownload]）と自動取得（画像の自動表示・送信者アイコン）は別の口で受け、
     * ダウンロードの失敗をタイムラインへ記録するのはボタンからの取得だけにする。開く・保存の失敗は
     * [DesktopAttachmentActions] が記録する。
     */
    fun attachmentUi(): AttachmentUi = AttachmentUi(
        states = attachmentStates.states,
        onDownload = { ref -> requestDownload(ref) },
        onCancel = { blobId -> cancelDownload(blobId) },
        onOpen = attachmentActions::open,
        onSave = attachmentActions::save,
        autoDisplayImages = config.autoDisplayImages,
        onAutoFetch = { ref -> startDownload(ref) },
    )

    /**
     * タイムラインの全文添付（kind=TEXT）の自動取得口を作る（§4.3）。
     * カードのような手動導線は持たず、表示時にキャッシュ経由で復号し全文文字列を返す（[FullTextCache.fetch]）。
     * 取得失敗は null を返し、呼び出し側（[to.sava.peranta.ui.ExpandableText]）は切り詰めプレビューのまま据え置く。
     */
    fun fullTextUi(): FullTextUi =
        FullTextUi(fetchFullText = { ref -> fullTextCache.fetch(ref) { attachmentCache.download(it) } })

    /** 取得 1 回の記録。[userRequested] は利用者がボタンで求めた取得か。読み書きは [downloadLock] の中で行う。 */
    private class DownloadRun(var userRequested: Boolean) {
        lateinit var job: Job
    }

    /**
     * 利用者がカードのボタン（表示・ダウンロード・再試行）で求めた取得を始める（§4.3）。失敗はタイムラインへ記録する。
     * 同じ blob の取得が既に進行中なら新たに始めずその取得を使い、その取得の失敗を記録の対象にする。
     */
    private fun requestDownload(ref: AttachmentRef) {
        startDownload(ref, userRequested = true)
    }

    /**
     * [ref] の添付をダウンロードする。既に進行中ならそのジョブを返し、二重起動しない。
     * 戻り値は完了を待てるジョブで、トーストへの画像差し込み（§4.3.1）が取得完了を待つのに使う。
     * 取得 1 回ごとに [DownloadRun] を登録し、[userRequested] が真なら利用者がボタンで求めた取得の印を付ける。
     */
    private fun startDownload(ref: AttachmentRef, userRequested: Boolean = false): Job {
        synchronized(downloadLock) {
            downloadRuns[ref.blobId]?.takeIf { it.job.isActive }?.let { current ->
                if (userRequested) current.userRequested = true
                return current.job
            }
            attachmentStates.markRunning(ref.blobId, ref.sizeBytes)
            val run = DownloadRun(userRequested)
            val job = toastScope.launch(start = CoroutineStart.LAZY) { download(ref, run) }
            run.job = job
            downloadRuns[ref.blobId] = run
            // 本体が走る前にキャンセルされた取得も、終わった時点で登録を外す。
            job.invokeOnCompletion { releaseDownload(ref.blobId, run) }
            job.start()
            return job
        }
    }

    /**
     * [run] として [ref] を取得し、結果を状態へ反映する。状態は、[run] とは別の取得が登録されていないときだけ書く。
     * キャンセルは記録せず、キャンセル済みの状態で終える。自分のジョブがキャンセルされていないのに
     * [CancellationException] が届いたときは、失敗として扱う。
     */
    private suspend fun download(ref: AttachmentRef, run: DownloadRun) {
        try {
            val file = attachmentCache.download(ref) { transferred ->
                markUnlessSuperseded(ref.blobId, run) { markProgress(ref.blobId, transferred, ref.sizeBytes) }
            }
            val thumbnail = decodeThumbnail(ref, file)
            markUnlessSuperseded(ref.blobId, run) { markCached(ref, thumbnail) }
            log.i { "attachment downloaded blobId=${ref.blobId}" }
        } catch (cancellation: CancellationException) {
            if (currentCoroutineContext().isActive) {
                failDownload(ref, run, cancellation)
            } else {
                endCancelledDownload(ref.blobId, run)
                throw cancellation
            }
        } catch (error: Exception) {
            if (currentCoroutineContext().isActive) {
                failDownload(ref, run, error)
            } else {
                endCancelledDownload(ref.blobId, run)
            }
        }
    }

    /**
     * 取得の失敗を反映する。自分の登録を外してから、利用者がボタンで求めた取得なら記録し、失敗の表示にする。
     * 再試行ボタンが出た時点で、失敗した取得の登録は残っていない。
     */
    private suspend fun failDownload(ref: AttachmentRef, run: DownloadRun, error: Exception) {
        // 例外そのものは流さない。ktor の例外メッセージには blob の取得先 URL（＝ホスト）が載る（§11）。
        log.w { "attachment download failed blobId=${ref.blobId} (${error::class.simpleName})" }
        if (releaseDownload(ref.blobId, run)) recordAttachmentError(ATTACHMENT_DOWNLOAD_FAILED_MESSAGE)
        markUnlessSuperseded(ref.blobId, run) { markFailed(ref.blobId, ref.sizeBytes) }
    }

    /**
     * キャンセルで止まった取得を、キャンセル済みの表示で終える。キャンセルの直後に一時ファイルへの書き出しが
     * 進捗を書くことがあるため、止まった時点で改めてキャンセル済みにする。
     */
    private fun endCancelledDownload(blobId: String, run: DownloadRun) {
        markUnlessSuperseded(blobId, run) { markCancelled(blobId) }
    }

    /** [blobId] に [run] とは別の取得が登録されていなければ、[write] で状態を書く。確認と書き込みは同じロックの中で行う。 */
    private inline fun markUnlessSuperseded(blobId: String, run: DownloadRun, write: AttachmentDownloadStates.() -> Unit) {
        synchronized(downloadLock) {
            val current = downloadRuns[blobId]
            if (current == null || current === run) attachmentStates.write()
        }
    }

    /** [blobId] に [run] が登録されていれば外す。戻り値は、[run] が利用者のボタンで求められた取得か。 */
    private fun releaseDownload(blobId: String, run: DownloadRun): Boolean = synchronized(downloadLock) {
        if (downloadRuns[blobId] === run) downloadRuns.remove(blobId)
        run.userRequested
    }

    /** [blobId] の進行中の取得のジョブ。無ければ null。 */
    private fun activeDownload(blobId: String): Job? = synchronized(downloadLock) {
        downloadRuns[blobId]?.job?.takeIf { it.isActive }
    }

    /** 進行中のダウンロードをキャンセルし、未取得の表示へ戻す。キャンセルは記録しない。 */
    private fun cancelDownload(blobId: String) {
        val run = synchronized(downloadLock) {
            attachmentStates.markCancelled(blobId)
            downloadRuns.remove(blobId)
        }
        run?.job?.cancel()
    }

    /**
     * 添付の操作の失敗をタイムラインへ記録する（§4.3・§10.1）。トーストは出さない。
     * 抑止の窓は、この feed へエラーを追記するほかの経路と共有する（[TimelineFeed.appendError]）。
     */
    private suspend fun recordAttachmentError(message: String) {
        try {
            feed.appendError(ErrorKind.OTHER, message, nowEpochMillis())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            log.w { "failed to record attachment error (${error::class.simpleName})" }
        }
    }

    /**
     * 画像添付を復号済みファイルからデコードしてサムネイルにする。失敗時は null（種別アイコンにフォールバック）。
     * 符号化サイズと展開後の画素数の双方に上限を掛ける（[shouldDecodeThumbnail]・[decodeImageWithinPixelLimit]）。
     */
    private fun decodeThumbnail(ref: AttachmentRef, file: File): ImageBitmap? {
        if (!shouldDecodeThumbnail(ref, file.length())) return null
        return try {
            decodeImageWithinPixelLimit(file.readBytes())?.toComposeImageBitmap()
        } catch (error: Exception) {
            log.w(error) { "thumbnail decode failed blobId=${ref.blobId}" }
            null
        }
    }

    /**
     * 保持するリソース（トーストコルーチンと HTTP クライアント）を閉じる。
     * 進行中のトーストジョブ（dismiss/mute 等の JSONL 追記を含む）の完了を待ってから HTTP を閉じる。
     */
    suspend fun close() {
        toastJob.cancelAndJoin()
        httpClient.close()
    }

    private companion object {
        /** トーストへ画像を差し込むために取得完了を待つ上限。 */
        const val TOAST_IMAGE_WAIT_MILLIS: Long = 10_000
    }
}
