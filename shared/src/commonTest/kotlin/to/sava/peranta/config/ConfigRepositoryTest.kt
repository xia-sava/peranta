package to.sava.peranta.config

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import to.sava.peranta.crypto.generateKey
import to.sava.peranta.filter.FilterMode
import to.sava.peranta.filter.FilterRule
import to.sava.peranta.filter.RuleAction
import to.sava.peranta.filter.mutePackage
import to.sava.peranta.model.Priority
import to.sava.peranta.net.isNtfyTopicName
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** topic 名の乱数部の長さ（§8）。 */
private const val RANDOM_SUFFIX_LENGTH_FOR_TEST = 16

/** 旧版の Android が UnifiedPush のエンドポイントを保存していた設定キー。 */
private const val LEGACY_ENDPOINT_KEY = "unifiedPushEndpoint"

class ConfigRepositoryTest {

    /** save した設定が load で同じ値に戻り、共有鍵とアクセストークンも SecretStore 経由で往復する。 */
    @Test
    fun saveThenLoadRoundTrips() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings), forceTls = false)
        val key = Base64.encode(generateKey())
        val config = PerantaConfig(
            host = "localhost",
            useTls = false,
            port = 8090,
            accessToken = "tok",
            deviceName = "desk",
            sharedKeyBase64 = key,
            keyId = "k1",
            receiveTopic = "peranta-dev-desk-abc",
        )
        repo.save(config)
        assertEquals(config, repo.load())
        assertTrue(repo.load().isReadyForReceive)
    }

    /** clear は保存済みの設定と共有鍵を消し、load が初期値を返す状態に戻す（§11）。 */
    @Test
    fun clearRemovesEverySettingAndSharedKey() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings), forceTls = false)
        repo.save(
            PerantaConfig(
                host = "peranta.example.com",
                accessToken = "tok",
                deviceName = "desk",
                sharedKeyBase64 = Base64.encode(generateKey()),
                keyId = "k1",
            ),
        )

        repo.clear()

        val cleared = repo.load()
        assertNull(cleared.accessToken)
        assertNull(cleared.deviceName)
        assertNull(cleared.sharedKeyBase64)
        assertNull(cleared.keyId)
        assertFalse(cleared.hasSharedKey)
        assertEquals(PerantaConfig().host, cleared.host)
    }

    /** 秘密の保管先が settings の外にある実装でも、clear は SecretStore へ消去を伝える（§11）。 */
    @Test
    fun clearAlsoClearsSecretsOutsideSettings() {
        val settings = MapSettings()
        val secretStore = SettingsSecretStore(MapSettings())
        val repo = ConfigRepository(settings, secretStore, forceTls = false)
        repo.save(
            PerantaConfig(
                accessToken = "tok",
                sharedKeyBase64 = Base64.encode(generateKey()),
                keyId = "k1",
            ),
        )

        repo.clear()

        assertNull(secretStore.loadSecret(SECRET_SHARED_KEY))
        assertNull(secretStore.loadSecret(SECRET_ACCESS_TOKEN))
    }

    /**
     * 素のまま保存する実装では、旧版が settings へ直に書いた共有鍵・アクセストークンを
     * そのまま読み出せる（保存形式を変えていない、§11）。
     */
    @Test
    fun loadsSecretsWrittenDirectlyIntoSettings() {
        val key = Base64.encode(generateKey())
        val settings = MapSettings()
        settings.putString(SECRET_SHARED_KEY, key)
        settings.putString(SECRET_ACCESS_TOKEN, "tok")
        val repo = ConfigRepository(settings, SettingsSecretStore(settings), forceTls = false)

        val loaded = repo.load()

        assertEquals(key, loaded.sharedKeyBase64)
        assertEquals("tok", loaded.accessToken)
    }

    /** リリース相当（forceTls）では TLS を常に有効として読み出し、保存値も書かない（§16）。 */
    @Test
    fun forceTlsAlwaysLoadsTrueAndSkipsPersisting() {
        val settings = MapSettings()
        val forced = ConfigRepository(settings, SettingsSecretStore(settings), forceTls = true)
        forced.save(PerantaConfig(useTls = false))
        assertTrue(forced.load().useTls)
        assertFalse(settings.hasKey(ConfigRepository.KEY_USE_TLS))
    }

    /** 開発相当（forceTls 無効）でも TLS の既定は有効で、明示して落としたときだけ無効になる（§16）。 */
    @Test
    fun devRepositoryDefaultsTlsOnAndHonorsStoredValue() {
        val settings = MapSettings()
        val dev = ConfigRepository(settings, SettingsSecretStore(settings), forceTls = false)
        assertTrue(dev.load().useTls)
        dev.save(PerantaConfig(useTls = false))
        assertFalse(dev.load().useTls)
    }

    /** 復号の準備は端末名・共有鍵・keyId が揃えば成立し、topic/host は要件に含めない。 */
    @Test
    fun decryptReadinessNeedsOnlyDecryptEssentials() {
        val ready = PerantaConfig(
            deviceName = "tablet",
            sharedKeyBase64 = Base64.encode(generateKey()),
            keyId = "k1",
        )
        assertTrue(ready.isReadyToDecrypt)
        assertFalse(ready.copy(deviceName = null).isReadyToDecrypt)
        assertFalse(ready.copy(sharedKeyBase64 = null).isReadyToDecrypt)
        assertFalse(ready.copy(keyId = null).isReadyToDecrypt)
    }

    /** 受信 topic が null の設定を保存しても、保存済みの受信 topic は消えない（§8）。 */
    @Test
    fun savingWithoutReceiveTopicKeepsStoredTopic() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        val topic = repo.ensureReceiveTopic()

        repo.save(PerantaConfig(deviceName = "phone", receiveTopic = null))

        assertEquals(topic, repo.load().receiveTopic)
        assertEquals(topic, repo.ensureReceiveTopic())
    }

    /** 受信 topic を持つ設定を保存すると、その値で置き換わる。 */
    @Test
    fun savingWithReceiveTopicReplacesStoredTopic() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        repo.ensureReceiveTopic()

        repo.save(PerantaConfig(receiveTopic = "peranta-dev-replaced"))

        assertEquals("peranta-dev-replaced", repo.load().receiveTopic)
    }

    /** Desktop は端末名を渡し、未設定なら端末名から名前部つきの topic を生成し、以後は同じ値を返す。 */
    @Test
    fun ensureReceiveTopicGeneratesAndPersists() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        val first = repo.ensureReceiveTopic("My Desk")
        assertTrue(first.startsWith("peranta-dev-my-desk-"), first)
        assertEquals(first, repo.ensureReceiveTopic("My Desk"))
        assertEquals(first, repo.load().receiveTopic)
    }

    /**
     * 端末名を渡さない（Android の）新規の端末では、名前部を持たない `peranta-dev-{乱数}` を採番して保存し、
     * 2 回目からは同じ値を返す（§8）。
     */
    @Test
    fun ensureReceiveTopicWithoutDeviceNameGeneratesTopicWithoutNamePart() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))

        val first = repo.ensureReceiveTopic()

        assertTrue(first.startsWith("peranta-dev-"), first)
        assertEquals(RANDOM_SUFFIX_LENGTH_FOR_TEST, first.removePrefix("peranta-dev-").length, first)
        assertTrue(isNtfyTopicName(first), first)
        assertEquals(first, repo.ensureReceiveTopic())
        assertEquals(first, repo.load().receiveTopic)
    }

    /**
     * 旧版の Android が保存した UnifiedPush のエンドポイント（`?up=1` つきを含む）からは、その topic を受信 topic として
     * 引き継ぎ、エンドポイントの値を消す（§8）。
     */
    @Test
    fun ensureReceiveTopicInheritsTopicFromLegacyEndpoint() {
        mapOf(
            "https://peranta.example.com/upAbc123def456?up=1" to "upAbc123def456",
            "https://peranta.example.com/upAbc123def456" to "upAbc123def456",
        ).forEach { (endpoint, expected) ->
            val settings = MapSettings()
            settings.putString(LEGACY_ENDPOINT_KEY, endpoint)
            val repo = ConfigRepository(settings, SettingsSecretStore(settings))

            val topic = repo.ensureReceiveTopic()

            assertEquals(expected, topic, endpoint)
            assertEquals(expected, repo.load().receiveTopic, endpoint)
            assertFalse(settings.hasKey(LEGACY_ENDPOINT_KEY), endpoint)
        }
    }

    /** 旧版のエンドポイントの topic が ntfy の topic 名の規則に合わなければ、引き継がずに採番し、エンドポイントの値も消す（§8）。 */
    @Test
    fun ensureReceiveTopicGeneratesWhenLegacyEndpointTopicViolatesRule() {
        listOf("https://peranta.example.com/up.bad?up=1", "https://peranta.example.com/", "").forEach { endpoint ->
            val settings = MapSettings()
            settings.putString(LEGACY_ENDPOINT_KEY, endpoint)
            val repo = ConfigRepository(settings, SettingsSecretStore(settings))

            val topic = repo.ensureReceiveTopic()

            assertTrue(topic.startsWith("peranta-dev-"), "$endpoint -> $topic")
            assertTrue(isNtfyTopicName(topic), "$endpoint -> $topic")
            assertFalse(settings.hasKey(LEGACY_ENDPOINT_KEY), endpoint)
        }
    }

    /** 規則に合う受信 topic が保存済みなら、旧版のエンドポイントがあってもそれを使い、エンドポイントの値は消す。 */
    @Test
    fun ensureReceiveTopicPrefersStoredTopicOverLegacyEndpoint() {
        val settings = MapSettings()
        settings.putString(ConfigRepository.KEY_RECEIVE_TOPIC, "peranta-dev-stored")
        settings.putString(LEGACY_ENDPOINT_KEY, "https://peranta.example.com/upAbc123def456?up=1")
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))

        assertEquals("peranta-dev-stored", repo.ensureReceiveTopic())
        assertFalse(settings.hasKey(LEGACY_ENDPOINT_KEY))
    }

    /**
     * 何も保存されていない端末で受信 topic を先に確定しても、タイムライン保持日数の既定が入る（§11）。
     * インストール直後かを「設定が 1 件も無いか」で見るため、受信 topic より先に保持日数を確定している。
     */
    @Test
    fun ensureReceiveTopicOnAFreshInstallKeepsTimelineRetentionDefault() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))

        repo.ensureReceiveTopic()

        assertEquals(ConfigRepository.DEFAULT_TIMELINE_RETENTION_DAYS, repo.load().timelineRetentionDays)
    }

    /** 既に使っている端末（旧版のエンドポイントがある）では、受信 topic を確定しても保持日数は無制限のまま（§11）。 */
    @Test
    fun ensureReceiveTopicOnAnExistingInstallKeepsRetentionUnlimited() {
        val settings = MapSettings()
        settings.putString(LEGACY_ENDPOINT_KEY, "https://peranta.example.com/upAbc123def456?up=1")
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))

        repo.ensureReceiveTopic()

        assertNull(repo.load().timelineRetentionDays)
    }

    /** topic 名の規則に合う保存値は ensureReceiveTopic が変えず、設定にもそのまま残る（§8）。 */
    @Test
    fun ensureReceiveTopicKeepsStoredTopicThatMatchesRule() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        val stored = "peranta-dev-desk_01-abcdefghijklmnop"
        settings.putString(ConfigRepository.KEY_RECEIVE_TOPIC, stored)

        assertEquals(stored, repo.ensureReceiveTopic("Other"))
        assertEquals(stored, settings.getString(ConfigRepository.KEY_RECEIVE_TOPIC, ""))
    }

    /** topic 名の規則に合わない保存値（日本語・長すぎる値）は採番し直して保存する（§8）。 */
    @Test
    fun ensureReceiveTopicRegeneratesStoredTopicThatViolatesRule() {
        listOf("peranta-dev-机-abcdefghijklmnop", "a".repeat(65)).forEach { stored ->
            val settings = MapSettings()
            val repo = ConfigRepository(settings, SettingsSecretStore(settings))
            settings.putString(ConfigRepository.KEY_RECEIVE_TOPIC, stored)

            val regenerated = repo.ensureReceiveTopic("My Desk")

            assertTrue(regenerated.startsWith("peranta-dev-my-desk-"), regenerated)
            assertTrue(isNtfyTopicName(regenerated), regenerated)
            assertEquals(regenerated, settings.getString(ConfigRepository.KEY_RECEIVE_TOPIC, ""))
        }
    }

    /**
     * generateReceiveTopic は端末名がどんな文字でも ntfy の topic 名の規則に合い、64 文字以内で、
     * 名前部は期待どおりに作られる（§8）。
     */
    @Test
    fun generateReceiveTopicBuildsNamePartFromDeviceName() {
        val cases = mapOf(
            "My Desk" to "my-desk",
            "日本語の端末" to "device",
            "Pixel 8 (work)!" to "pixel-8-work",
            "a!!__??b" to "a-b",
            "---" to "device",
            "x".repeat(24) + "!" to "x".repeat(24),
            // 24 文字で切った位置が `-` のとき、端に `-` を残さない。
            "a".repeat(23) + " bbb" to "a".repeat(23),
            "a".repeat(100) to "a".repeat(24),
        )
        cases.forEach { (deviceName, expectedNamePart) ->
            val topic = generateReceiveTopic(deviceName)

            assertTrue(isNtfyTopicName(topic), topic)
            assertTrue(topic.length <= 64, topic)
            assertTrue(topic.startsWith("peranta-dev-$expectedNamePart-"), "$deviceName -> $topic")
            assertEquals(
                "peranta-dev-$expectedNamePart-".length + RANDOM_SUFFIX_LENGTH_FOR_TEST,
                topic.length,
                "$deviceName -> $topic",
            )
        }
    }

    /** 端末名が null なら名前部を持たず、`peranta-dev-` の直後に乱数 16 文字が続く（§8）。 */
    @Test
    fun generateReceiveTopicWithoutDeviceNameHasNoNamePart() {
        val topic = generateReceiveTopic()

        assertTrue(topic.startsWith("peranta-dev-"), topic)
        assertTrue(isNtfyTopicName(topic), topic)
        val suffix = topic.removePrefix("peranta-dev-")
        assertEquals(RANDOM_SUFFIX_LENGTH_FOR_TEST, suffix.length, topic)
        assertTrue(suffix.all { it in 'a'..'z' || it in '0'..'9' }, topic)
    }

    /** isNtfyTopicName は英数字・`-`・`_` の 1〜64 文字だけを通す（§8）。 */
    @Test
    fun isNtfyTopicNameAcceptsOnlyRuleConformingNames() {
        listOf("a", "a".repeat(64), "peranta-dev_01-AZ").forEach {
            assertTrue(isNtfyTopicName(it), it)
        }
        listOf("", "a".repeat(65), "a.b", "a~b", "a b", "日本語", "a/b", "a\n").forEach {
            assertFalse(isNtfyTopicName(it), it)
        }
    }

    /** 送信ロール関連の項目（モード・配送先・ルール・フラグ）も往復する。 */
    @Test
    fun sendRoleFieldsRoundTrip() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        val config = PerantaConfig(
            deviceName = "phone",
            sendEnabled = true,
            smsDirectReceive = false,
            filterMode = FilterMode.ALLOWLIST,
            deliveryTopics = listOf("peranta-dev-desk-abc", "peranta-updXYZ"),
            filterRules = listOf(
                FilterRule("com.example.bank", RuleAction.INCLUDE, priorityOverride = Priority.HIGH),
                FilterRule("com.android.shell", RuleAction.INCLUDE, redact = true),
            ),
            persistSensitiveHistory = true,
            otpSenderPackages = listOf("com.example.bank", "com.example.auth"),
        )
        repo.save(config)
        val loaded = repo.load()
        assertTrue(loaded.sendEnabled)
        assertFalse(loaded.smsDirectReceive)
        assertEquals(FilterMode.ALLOWLIST, loaded.filterMode)
        assertEquals(config.deliveryTopics, loaded.deliveryTopics)
        assertEquals(config.filterRules, loaded.filterRules)
        assertTrue(loaded.persistSensitiveHistory)
        assertEquals(config.otpSenderPackages, loaded.otpSenderPackages)
    }

    /** 既定値の config を保存・読込すると送信ロールは無効・denylist・配送先空に戻る。 */
    @Test
    fun sendRoleDefaultsRoundTrip() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        repo.save(PerantaConfig())
        val loaded = repo.load()
        assertFalse(loaded.sendEnabled)
        assertTrue(loaded.smsDirectReceive)
        assertEquals(FilterMode.DENYLIST, loaded.filterMode)
        assertTrue(loaded.deliveryTopics.isEmpty())
        assertTrue(loaded.filterRules.isEmpty())
        assertFalse(loaded.persistSensitiveHistory)
        assertTrue(loaded.otpSenderPackages.isEmpty())
        assertFalse(loaded.isReadyForSend)
    }

    /**
     * このアプリが読み書きしない設定キーは、次の保存で端末から取り除かれる。失効端末の一覧と、受信テスト合格時の
     * アクセストークンの指紋がこれに当たる。
     */
    @Test
    fun droppedSettingKeysAreRemovedOnSave() {
        mapOf(
            "revokedDeviceIds" to "dev-lost\ndev-old",
            "selfTestPassedTokenFingerprint" to "0123456789abcdef",
        ).forEach { (key, value) ->
            val settings = MapSettings()
            settings.putString(key, value)
            val repo = ConfigRepository(settings, SettingsSecretStore(settings))

            repo.save(PerantaConfig())

            assertFalse(settings.hasKey(key), key)
        }
    }

    /** 仕事用プロファイルの転送は save/load で往復し、既定は転送しない（§3.1）。 */
    @Test
    fun forwardWorkProfileNotificationsRoundTrips() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        repo.save(PerantaConfig())
        assertFalse(repo.load().forwardWorkProfileNotifications)
        repo.save(PerantaConfig(forwardWorkProfileNotifications = true))
        assertTrue(repo.load().forwardWorkProfileNotifications)
    }

    /** タイムライン保持日数は port と同じ optional int として save/load で往復し、未設定なら null に戻る（§11）。 */
    @Test
    fun timelineRetentionDaysRoundTrips() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        repo.save(PerantaConfig(timelineRetentionDays = 30))
        assertEquals(30, repo.load().timelineRetentionDays)
        repo.save(PerantaConfig(timelineRetentionDays = null))
        assertNull(repo.load().timelineRetentionDays)
    }

    /** 何も保存されていない端末（インストール直後）にはタイムライン保持日数の既定を与える（§11）。 */
    @Test
    fun timelineRetentionDaysDefaultsOnAFreshInstall() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))

        assertEquals(ConfigRepository.DEFAULT_TIMELINE_RETENTION_DAYS, repo.load().timelineRetentionDays)
    }

    /**
     * 既に使っている端末では保持日数を無制限のままにする（§11）。
     * 既定を有限にしたことで、保持日数を自分で決めていない利用者の履歴が消えてはいけない。
     */
    @Test
    fun timelineRetentionDaysStaysUnlimitedOnAnExistingInstall() {
        val settings = MapSettings()
        settings.putString(ConfigRepository.KEY_DEVICE_NAME, "phone")
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))

        assertNull(repo.load().timelineRetentionDays)
    }

    /** updateFilterRules は変換結果を filterRules だけへ反映し、他項目は保つ。 */
    @Test
    fun updateFilterRulesAppliesTransformAndKeepsOtherFields() = runTest {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        repo.save(PerantaConfig(deviceName = "phone", sendEnabled = true))
        val updated = repo.updateFilterRules { rules -> mutePackage(rules, "com.spam") }
        assertEquals(listOf(FilterRule("com.spam", RuleAction.EXCLUDE)), updated)
        val loaded = repo.load()
        assertEquals(listOf(FilterRule("com.spam", RuleAction.EXCLUDE)), loaded.filterRules)
        assertEquals("phone", loaded.deviceName)
        assertTrue(loaded.sendEnabled)
    }

    /** 変換が同じインスタンスを返したときは書き込まず、その一覧をそのまま返す。 */
    @Test
    fun updateFilterRulesSkipsWriteWhenUnchanged() = runTest {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        repo.save(PerantaConfig(filterRules = listOf(FilterRule("com.spam", RuleAction.EXCLUDE))))
        var received: List<FilterRule>? = null
        val result = repo.updateFilterRules { rules ->
            received = rules
            rules
        }
        assertSame(received, result)
        assertEquals(listOf(FilterRule("com.spam", RuleAction.EXCLUDE)), repo.load().filterRules)
    }

    /**
     * save と updateFilterRules を実スレッドで並行に呼び出しても、共有ロックにより書き込みが直列化され、
     * 例外や壊れた（デコード不能な）状態にならない。
     */
    @Test
    fun saveAndUpdateFilterRulesShareExclusionUnderConcurrency() = runTest {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        val iterations = 200

        coroutineScope {
            launch(Dispatchers.Default) {
                repeat(iterations) { i -> repo.save(PerantaConfig(deviceName = "phone-$i")) }
            }
            launch(Dispatchers.Default) {
                repeat(iterations) { i -> repo.updateFilterRules { rules -> mutePackage(rules, "com.spam$i") } }
            }
        }

        val loaded = repo.load()
        assertTrue(loaded.deviceName?.startsWith("phone-") == true)
        assertTrue(loaded.filterRules.all { it.action == RuleAction.EXCLUDE })
    }

    /** 全文添付トグルは既定 true で、false に設定しても save/load で往復する（§4.3）。 */
    @Test
    fun attachFullTextToggleRoundTrips() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        assertTrue(repo.load().attachFullTextWhenTruncated)
        repo.save(PerantaConfig(attachFullTextWhenTruncated = false))
        assertFalse(repo.load().attachFullTextWhenTruncated)
        repo.save(PerantaConfig(attachFullTextWhenTruncated = true))
        assertTrue(repo.load().attachFullTextWhenTruncated)
    }

    /** 画像の自動表示トグルは既定 true で、false に設定しても save/load で往復する（§4.3）。 */
    @Test
    fun autoDisplayImagesToggleRoundTrips() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        assertTrue(repo.load().autoDisplayImages)
        repo.save(PerantaConfig(autoDisplayImages = false))
        assertFalse(repo.load().autoDisplayImages)
        repo.save(PerantaConfig(autoDisplayImages = true))
        assertTrue(repo.load().autoDisplayImages)
    }

    /** まとめて消す前の確認トグルは既定 true で、false に設定しても save/load で往復する（§10.1）。 */
    @Test
    fun confirmDismissAllToggleRoundTrips() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        assertTrue(repo.load().confirmDismissAll)
        repo.save(PerantaConfig(confirmDismissAll = false))
        assertFalse(repo.load().confirmDismissAll)
        repo.save(PerantaConfig(confirmDismissAll = true))
        assertTrue(repo.load().confirmDismissAll)
    }

    /** 受信時の通知トグルは既定 true で、false に設定しても save/load で往復する（§3.2 / §3.3）。 */
    @Test
    fun notifyOnReceiveToggleRoundTrips() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        assertTrue(repo.load().notifyOnReceive)
        repo.save(PerantaConfig(notifyOnReceive = false))
        assertFalse(repo.load().notifyOnReceive)
        repo.save(PerantaConfig(notifyOnReceive = true))
        assertTrue(repo.load().notifyOnReceive)
    }

    /** 共有鍵未設定の config を保存すると鍵はクリアされ、load で null になる。 */
    @Test
    fun savingWithoutKeyClearsStoredKey() {
        val settings = MapSettings()
        val repo = ConfigRepository(settings, SettingsSecretStore(settings))
        repo.save(PerantaConfig(sharedKeyBase64 = Base64.encode(generateKey())))
        repo.save(PerantaConfig(sharedKeyBase64 = null))
        assertNull(repo.load().sharedKeyBase64)
    }
}
