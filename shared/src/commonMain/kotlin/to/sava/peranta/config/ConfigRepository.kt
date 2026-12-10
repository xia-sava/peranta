package to.sava.peranta.config

import com.russhwolf.settings.Settings
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import to.sava.peranta.filter.FilterMode
import to.sava.peranta.filter.FilterRule
import to.sava.peranta.filter.decodeFilterRules
import to.sava.peranta.filter.encodeFilterRules
import to.sava.peranta.net.isNtfyTopicName
import to.sava.peranta.roster.topicOf
import kotlin.uuid.Uuid

/**
 * [PerantaConfig] を multiplatform-settings に読み書きする。
 * 共有鍵とアクセストークンは [SecretStore] 経由で保管し、その他の項目は settings に直接保存する。
 *
 * [forceTls] が真（リリースビルド・既定）のとき TLS は常に有効として読み出し、保存もしない。
 * 偽（Android の debug ビルド / Desktop の devMode）のときは保存値を尊重するが、既定は有効で、
 * 平文にするには明示して落とす必要がある。開発でも接続先は TLS の本番サーバであることが通例で、
 * 既定を無効にすると保存値を持たない端末が黙って平文へ落ちるため。境界はビルド種別であり、
 * 実行時に切り替わることはない（§16）。
 */
class ConfigRepository(
    private val settings: Settings,
    private val secretStore: SecretStore = createSecretStore(settings),
    private val forceTls: Boolean = true,
) {

    fun load(): PerantaConfig =
        PerantaConfig(
            host = settings.getString(KEY_HOST, DEFAULT_HOST),
            useTls = if (forceTls) true else settings.getBoolean(KEY_USE_TLS, true),
            port = if (settings.hasKey(KEY_PORT)) settings.getInt(KEY_PORT, 0) else null,
            accessToken = secretStore.loadSecret(SECRET_ACCESS_TOKEN),
            deviceId = settings.getStringOrNull(KEY_DEVICE_ID),
            deviceName = settings.getStringOrNull(KEY_DEVICE_NAME),
            sharedKeyBase64 = secretStore.loadSecret(SECRET_SHARED_KEY),
            keyId = settings.getStringOrNull(KEY_KEY_ID),
            receiveTopic = settings.getStringOrNull(KEY_RECEIVE_TOPIC),
            controlTopic = settings.getStringOrNull(KEY_CONTROL_TOPIC),
            blobTopic = settings.getStringOrNull(KEY_BLOB_TOPIC),
            sendEnabled = settings.getBoolean(KEY_SEND_ENABLED, false),
            smsDirectReceive = settings.getBoolean(KEY_SMS_DIRECT_RECEIVE, true),
            forwardWorkProfileNotifications = settings.getBoolean(KEY_FORWARD_WORK_PROFILE, false),
            filterMode = loadFilterMode(),
            deliveryTopics = loadDeliveryTopics(),
            filterRules = decodeFilterRules(settings.getStringOrNull(KEY_FILTER_RULES)),
            persistSensitiveHistory = settings.getBoolean(KEY_PERSIST_SENSITIVE, false),
            otpSenderPackages = loadCsvList(KEY_OTP_SENDERS),
            attachFullTextWhenTruncated = settings.getBoolean(KEY_ATTACH_FULL_TEXT, true),
            timelineRetentionDays = ensureTimelineRetentionDays(),
            autoDisplayImages = settings.getBoolean(KEY_AUTO_DISPLAY_IMAGES, true),
            confirmDismissAll = settings.getBoolean(KEY_CONFIRM_DISMISS_ALL, true),
            notifyOnReceive = settings.getBoolean(KEY_NOTIFY_ON_RECEIVE, true),
            attachNotificationImages = settings.getBoolean(KEY_ATTACH_NOTIFICATION_IMAGES, true),
            verboseLogging = settings.getBoolean(KEY_VERBOSE_LOGGING, false),
        )

    /**
     * 設定を全キー書き戻しで保存する。[updateFilterRules] と同じ排他ロックを取り、
     * 端末内で並行する load→変更→save と updateFilterRules（mute/unmute）の書き込みが
     * 互いを破壊しないようにする（詳細は [configMutex] を参照）。
     *
     * 受信 topic は、[PerantaConfig.receiveTopic] が null なら保存済みの値を残す。受信 topic は FCM の購読・カーソル・
     * 送信端末のロスターと結びついており（§8）、消えると次の確定（[ensureReceiveTopic]）で別の topic が採番されるため。
     */
    fun save(config: PerantaConfig): Unit = runBlocking {
        configMutex.withLock { saveLocked(config) }
    }

    private fun saveLocked(config: PerantaConfig) {
        UNUSED_KEYS.forEach { settings.remove(it) }
        settings.putString(KEY_HOST, config.host)
        if (!forceTls) settings.putBoolean(KEY_USE_TLS, config.useTls)
        config.port?.let { settings.putInt(KEY_PORT, it) } ?: settings.remove(KEY_PORT)
        putOrClearSecret(SECRET_ACCESS_TOKEN, config.accessToken)
        putOrRemove(KEY_DEVICE_ID, config.deviceId)
        putOrRemove(KEY_DEVICE_NAME, config.deviceName)
        putOrRemove(KEY_KEY_ID, config.keyId)
        config.receiveTopic?.let { settings.putString(KEY_RECEIVE_TOPIC, it) }
        putOrRemove(KEY_CONTROL_TOPIC, config.controlTopic)
        putOrRemove(KEY_BLOB_TOPIC, config.blobTopic)
        settings.putBoolean(KEY_SEND_ENABLED, config.sendEnabled)
        settings.putBoolean(KEY_SMS_DIRECT_RECEIVE, config.smsDirectReceive)
        settings.putBoolean(KEY_FORWARD_WORK_PROFILE, config.forwardWorkProfileNotifications)
        settings.putString(KEY_FILTER_MODE, config.filterMode.name)
        settings.putString(KEY_DELIVERY_TOPICS, config.deliveryTopics.joinToString(TOPIC_SEPARATOR))
        settings.putString(KEY_FILTER_RULES, encodeFilterRules(config.filterRules))
        settings.putBoolean(KEY_PERSIST_SENSITIVE, config.persistSensitiveHistory)
        settings.putString(KEY_OTP_SENDERS, config.otpSenderPackages.joinToString(TOPIC_SEPARATOR))
        settings.putBoolean(KEY_ATTACH_FULL_TEXT, config.attachFullTextWhenTruncated)
        config.timelineRetentionDays
            ?.let { settings.putInt(KEY_TIMELINE_RETENTION_DAYS, it) }
            ?: settings.remove(KEY_TIMELINE_RETENTION_DAYS)
        settings.putBoolean(KEY_AUTO_DISPLAY_IMAGES, config.autoDisplayImages)
        settings.putBoolean(KEY_CONFIRM_DISMISS_ALL, config.confirmDismissAll)
        settings.putBoolean(KEY_NOTIFY_ON_RECEIVE, config.notifyOnReceive)
        settings.putBoolean(KEY_ATTACH_NOTIFICATION_IMAGES, config.attachNotificationImages)
        settings.putBoolean(KEY_VERBOSE_LOGGING, config.verboseLogging)
        putOrClearSecret(SECRET_SHARED_KEY, config.sharedKeyBase64)
    }

    /** deviceId を確定した設定を読む。ペイロードの from と宛先検証に使う。 */
    fun loadWithDeviceId(): PerantaConfig = load().copy(deviceId = ensureDeviceId())

    /**
     * 端末に保存した設定を全て消す（§11）。共有鍵とアクセストークンも破棄するため、
     * 以後は初期設定からやり直しになる。
     * 秘密の保管先は settings の外にある実装もあるため、settings の消去とは別に [SecretStore] へも消去を求める。
     */
    fun clear(): Unit = runBlocking {
        configMutex.withLock {
            SECRET_NAMES.forEach { secretStore.clearSecret(it) }
            settings.clear()
        }
    }

    /**
     * フィルタルールだけを排他的に読み書き更新する（§7 のアプリフィルタ操作向け）。
     * [save] と違い共有鍵の再保存など他項目には触れないため、チェックボックス操作のたびに呼んでも軽い。
     * [transform] が入力と同じインスタンスを返したときは変化なしとみなし、書き込みを省く。
     * 更新後のルール一覧を返す。排他制御は [save] と共通のロックで行い、
     * 端末内で並行する load→変更→save の競合を避ける（詳細は [configMutex] を参照）。
     */
    suspend fun updateFilterRules(
        transform: (List<FilterRule>) -> List<FilterRule>,
    ): List<FilterRule> = configMutex.withLock {
        val current = decodeFilterRules(settings.getStringOrNull(KEY_FILTER_RULES))
        val updated = transform(current)
        if (updated !== current) {
            settings.putString(KEY_FILTER_RULES, encodeFilterRules(updated))
        }
        updated
    }

    private fun loadFilterMode(): FilterMode =
        settings.getStringOrNull(KEY_FILTER_MODE)
            ?.let { name -> FilterMode.entries.firstOrNull { it.name == name } }
            ?: FilterMode.DENYLIST

    private fun loadDeliveryTopics(): List<String> = loadCsvList(KEY_DELIVERY_TOPICS)

    /**
     * タイムライン履歴の保持日数を返す（§11）。保存済みの値があればそれを使う。
     * 値が無く、かつ設定が 1 件も保存されていない端末（＝インストール直後）には
     * [DEFAULT_TIMELINE_RETENTION_DAYS] を採番して永続化する。既に使っている端末では
     * null（日数による剪定なし）のままとし、保持日数を自分で決めていない利用者の履歴が
     * 更新をきっかけに消えないようにする。
     */
    private fun ensureTimelineRetentionDays(): Int? = when {
        settings.hasKey(KEY_TIMELINE_RETENTION_DAYS) -> settings.getInt(KEY_TIMELINE_RETENTION_DAYS, 0)
        settings.keys.isNotEmpty() -> null
        else -> DEFAULT_TIMELINE_RETENTION_DAYS.also { settings.putInt(KEY_TIMELINE_RETENTION_DAYS, it) }
    }

    /** [key] に区切り文字連結で保存された文字列一覧を読み出す。 */
    private fun loadCsvList(key: String): List<String> =
        settings.getStringOrNull(key)
            ?.split(TOPIC_SEPARATOR)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    /**
     * 自分の受信 topic を確定して返す（§8）。[save] と共通の排他（[configMutex]）の中で、次の順に行う。
     * 1. タイムライン履歴の保持日数を確定する（[ensureTimelineRetentionDays]）。インストール直後かを「設定が 1 件も
     *    無いか」で見るため、受信 topic を書くより先に済ませる。
     * 2. 保存済みの受信 topic が ntfy の topic 名の規則（[isNtfyTopicName]）に合えば、それを使う。
     * 3. 保存済みの受信 topic が無い、または規則に合わなければ、旧版の Android が UnifiedPush のエンドポイントとして保存した値から topic を取り出し
     *    （[legacyEndpointTopic]）、規則に合えばそれを引き継ぐ。FCM の購読・カーソル・送信端末のロスターがその topic の
     *    まま続く。合わなければ [generateReceiveTopic] で採番する。Android は [deviceName] を渡さず名前部を持たない
     *    topic にし、Desktop は端末名を渡して名前部つきの topic にする。
     * 4. 旧版のエンドポイントの値を消す。
     */
    fun ensureReceiveTopic(deviceName: String? = null): String = runBlocking {
        configMutex.withLock {
            ensureTimelineRetentionDays()
            val topic = settings.getStringOrNull(KEY_RECEIVE_TOPIC)?.takeIf(::isNtfyTopicName)
                ?: (legacyEndpointTopic() ?: generateReceiveTopic(deviceName))
                    .also { settings.putString(KEY_RECEIVE_TOPIC, it) }
            settings.remove(LEGACY_KEY_UNIFIED_PUSH_ENDPOINT)
            topic
        }
    }

    /**
     * 旧版の Android が保存した UnifiedPush のエンドポイントの topic（[topicOf]。`?up=1` などのクエリは落ちる）。
     * 値が無い、または topic が ntfy の topic 名の規則に合わないときは null。
     */
    private fun legacyEndpointTopic(): String? =
        settings.getStringOrNull(LEGACY_KEY_UNIFIED_PUSH_ENDPOINT)
            ?.let(::topicOf)
            ?.takeIf(::isNtfyTopicName)

    /**
     * この端末の安定 ID を返す。未設定なら生成して永続化する。
     * 一度確定した ID は端末名を変えても不変で、ペイロードの from/to に使う。
     */
    fun ensureDeviceId(): String =
        settings.getStringOrNull(KEY_DEVICE_ID) ?: generateDeviceId().also {
            settings.putString(KEY_DEVICE_ID, it)
        }

    /**
     * control topic を返す。未設定なら生成して永続化する（§8）。
     * 全端末で共有する topic のため、設定元端末で確定した値をペアリングで配布する。
     */
    fun ensureControlTopic(): String =
        settings.getStringOrNull(KEY_CONTROL_TOPIC) ?: generateControlTopic().also {
            settings.putString(KEY_CONTROL_TOPIC, it)
        }

    /**
     * blob topic を返す。未設定なら生成して永続化する（§8、§4.3）。
     * 全端末で共有する topic のため、設定元端末で確定した値をペアリングで配布する。
     */
    fun ensureBlobTopic(): String =
        settings.getStringOrNull(KEY_BLOB_TOPIC) ?: generateBlobTopic().also {
            settings.putString(KEY_BLOB_TOPIC, it)
        }

    private fun putOrRemove(key: String, value: String?) {
        value?.let { settings.putString(key, it) } ?: settings.remove(key)
    }

    private fun putOrClearSecret(name: String, value: String?) {
        value?.let { secretStore.storeSecret(name, it) } ?: secretStore.clearSecret(name)
    }

    companion object {
        const val KEY_HOST = "host"
        const val KEY_USE_TLS = "useTls"
        const val KEY_PORT = "port"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_DEVICE_NAME = "deviceName"
        const val KEY_KEY_ID = "keyId"
        const val KEY_RECEIVE_TOPIC = "receiveTopic"
        const val KEY_CONTROL_TOPIC = "controlTopic"
        const val KEY_BLOB_TOPIC = "blobTopic"
        const val KEY_SEND_ENABLED = "sendEnabled"
        const val KEY_SMS_DIRECT_RECEIVE = "smsDirectReceive"
        const val KEY_FORWARD_WORK_PROFILE = "forwardWorkProfileNotifications"
        const val KEY_FILTER_MODE = "filterMode"
        const val KEY_DELIVERY_TOPICS = "deliveryTopics"
        const val KEY_FILTER_RULES = "filterRules"
        const val KEY_PERSIST_SENSITIVE = "persistSensitiveHistory"
        const val KEY_OTP_SENDERS = "otpSenderPackages"
        const val KEY_ATTACH_FULL_TEXT = "attachFullTextWhenTruncated"
        const val KEY_TIMELINE_RETENTION_DAYS = "timelineRetentionDays"
        const val KEY_AUTO_DISPLAY_IMAGES = "autoDisplayImages"
        const val KEY_CONFIRM_DISMISS_ALL = "confirmDismissAll"
        const val KEY_NOTIFY_ON_RECEIVE = "notifyOnReceive"
        const val KEY_ATTACH_NOTIFICATION_IMAGES = "attachNotificationImages"
        const val KEY_VERBOSE_LOGGING = "verboseLogging"

        /**
         * インストール直後の端末に与えるタイムライン履歴の保持日数（§11）。
         * 端末を他人に触られたときに読める履歴の古さに天井を置きつつ、
         * 見返す用途では気づかない長さにする。
         */
        const val DEFAULT_TIMELINE_RETENTION_DAYS = 90

        /** 配送先 topic を settings に 1 文字列で保持する際の区切り。 */
        private const val TOPIC_SEPARATOR = "\n"

        /**
         * このアプリが読み書きしない設定キー。保存のたびに取り除き、
         * 使われない値が端末に残り続けないようにする。
         */
        private val UNUSED_KEYS = listOf("revokedDeviceIds", "selfTestPassedTokenFingerprint")

        /**
         * 旧版の Android が UnifiedPush のエンドポイントを保存していたキー。受信 topic の確定（[ensureReceiveTopic]）が
         * 読んで引き継ぎ、消す。[UNUSED_KEYS] には入れない。引き継ぐ前の保存で消えると、その topic を失うため。
         */
        private const val LEGACY_KEY_UNIFIED_PUSH_ENDPOINT = "unifiedPushEndpoint"

        /**
         * [save]・[updateFilterRules]・[ensureReceiveTopic] の書き込みを直列化するロック。
         * [ConfigRepository] は同じ設定ストアに対して都度生成されるため、インスタンス間で共有できるよう
         * companion に置く。いずれの内部処理も中断を挟まない同期処理のみで、互いを再帰的に
         * 呼び出すこともないため、非再入ロックのままデッドロックは起きない。この前提を崩さないよう、
         * これらの実装からは互いを呼び出さないこと。
         */
        private val configMutex = Mutex()
    }
}

private const val RANDOM_SUFFIX_LENGTH = 16
private const val TOPIC_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

/** 推測困難な topic 末尾のランダム文字列を生成する（§8）。 */
private fun randomTopicSuffix(): String = buildString {
    repeat(RANDOM_SUFFIX_LENGTH) {
        append(TOPIC_ALPHABET[CryptographyRandom.Default.nextInt(TOPIC_ALPHABET.length)])
    }
}

private const val DEVICE_NAME_PART_MAX_LENGTH = 24
private const val FALLBACK_DEVICE_NAME_PART = "device"
private val NON_TOPIC_NAME_CHARS = Regex("[^a-z0-9]+")

/**
 * 端末名から topic 名に使う名前部を作る（§8）。小文字にし、`a-z0-9` 以外の連なりを `-` 1 つにして
 * [DEVICE_NAME_PART_MAX_LENGTH] 文字に切り、両端の `-` を落とす。空になれば [FALLBACK_DEVICE_NAME_PART]。
 */
private fun topicNamePartOf(deviceName: String): String =
    deviceName.lowercase()
        .replace(NON_TOPIC_NAME_CHARS, "-")
        .take(DEVICE_NAME_PART_MAX_LENGTH)
        .trim('-')
        .ifEmpty { FALLBACK_DEVICE_NAME_PART }

/**
 * 受信端末のエンドポイント topic を採番する（§8）。結果は [isNtfyTopicName] を満たす。
 * [deviceName] があれば `peranta-dev-{name}-{random}`、null なら名前部を持たない `peranta-dev-{random}` にする。
 */
fun generateReceiveTopic(deviceName: String? = null): String =
    listOfNotNull("peranta-dev", deviceName?.let(::topicNamePartOf), randomTopicSuffix())
        .joinToString("-")

/** 全端末共有の control topic を採番する（§8）。 */
fun generateControlTopic(): String = "peranta-control-${randomTopicSuffix()}"

/** 全端末共有の blob topic を採番する（§8、§4.3）。 */
fun generateBlobTopic(): String = "peranta-blob-${randomTopicSuffix()}"

/** 端末の安定 ID（ランダム UUID）を生成する。 */
fun generateDeviceId(): String = Uuid.random().toString()
