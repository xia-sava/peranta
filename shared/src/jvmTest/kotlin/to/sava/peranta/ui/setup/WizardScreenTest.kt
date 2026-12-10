package to.sava.peranta.ui.setup

import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import com.russhwolf.settings.MapSettings
import to.sava.peranta.config.ConfigRepository
import to.sava.peranta.config.PerantaConfig
import to.sava.peranta.net.SelfTestResult
import to.sava.peranta.net.SelfTestStatus
import to.sava.peranta.pairing.PairingImportController
import to.sava.peranta.pairing.SettingsController
import to.sava.peranta.platform.PlatformCapabilities
import to.sava.peranta.ui.HealthCheckItem
import to.sava.peranta.ui.HealthChecker
import to.sava.peranta.ui.TAG_PAIRING_MANUAL_INPUT
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WizardScreenTest {

    private class FakeProvider(private val result: List<SetupItemUi> = emptyList()) : SetupItemsProvider {
        override suspend fun items(): List<SetupItemUi> = result
    }

    private val emptyHealthChecker = HealthChecker { emptyList<HealthCheckItem>() }

    /** Desktop 相当の caps（自動起動を持ち、通知捕捉・SMS・受信のセットアップ・POST_NOTIFICATIONS は持たない）。 */
    private val desktopCaps = PlatformCapabilities(
        canCaptureNotifications = false,
        canReceiveSms = false,
        hasReceiveSetup = false,
        requiresPostNotificationsPermission = false,
        supportsAutoStart = true,
    )

    /** Android 相当の caps（通知捕捉・SMS・受信のセットアップ・POST_NOTIFICATIONS を持ち、自動起動は持たない）。 */
    private val androidCaps = PlatformCapabilities(
        canCaptureNotifications = true,
        canReceiveSms = true,
        hasReceiveSetup = true,
        requiresPostNotificationsPermission = true,
        supportsAutoStart = false,
    )

    private fun autostartItem(status: SetupStatus): SetupItemUi =
        SetupItemUi(
            id = WizardFlow.ITEM_AUTOSTART,
            title = "ログオン時の自動起動",
            description = null,
            status = status,
            statusDetail = null,
            action = SetupAction(label = "登録する", run = {}),
        )

    /** 許可済みの通知の表示。「転送しない」の経路で受信の手順の前に通るページの項目。 */
    private val postNotificationsDone = SetupItemUi(
        id = WizardFlow.ITEM_POST_NOTIFICATIONS,
        title = "通知の表示",
        description = null,
        status = SetupStatus.DONE,
        statusDetail = null,
        action = SetupAction(label = "設定を開く", run = {}),
    )

    /** 受信のセットアップの手順を、FCM の購読の状態 [fcmState] と受信テストの状態 [selfTestStatus] で組む。 */
    private fun receiveItems(
        fcmState: FcmSetupState,
        selfTestStatus: SelfTestStatus,
        onRunSelfTest: () -> Unit = {},
    ): List<SetupItemUi> =
        receiveSetupItems(
            fcmState = fcmState,
            selfTestStatus = selfTestStatus,
            onResubscribe = {},
            onRunSelfTest = onRunSelfTest,
        )

    /**
     * 受信テストを走らせると、そのあと [RUNNING_LOADS] 回の読み込みのあいだ実行中を返し、続けて合格を返す供給元。
     * 実行中が、操作の直後に必ず行う 3 回の自動再チェックより長く続く様子を模す。
     */
    private inner class RunningSelfTestProvider : SetupItemsProvider {
        private var calls = 0
        private var startedAt: Int? = null

        override suspend fun items(): List<SetupItemUi> {
            calls++
            val status = when (val started = startedAt) {
                null -> SelfTestStatus.NotRun
                else -> if (calls - started <= RUNNING_LOADS) {
                    SelfTestStatus.Running
                } else {
                    SelfTestStatus.Done(SelfTestResult.Delivered, 0L)
                }
            }
            return listOf(postNotificationsDone) +
                receiveItems(FcmSetupState.SUBSCRIBED, status, onRunSelfTest = { startedAt = calls })
        }
    }

    /** hasSharedKey・端末名まで揃った設定。Android の再入で役割ページから始まる。 */
    private fun pairedConfig(): PerantaConfig = PerantaConfig(
        host = "peranta.example.com",
        accessToken = "tk",
        deviceName = "phone-1",
        sharedKeyBase64 = Base64.encode(ByteArray(32)),
        keyId = "1",
    )

    /** isReadyForSend まで揃った設定。Desktop の再入で自動起動ページから始まる。 */
    private fun readyForSendConfig(): PerantaConfig = pairedConfig().copy(controlTopic = "control-topic")

    // --- ページ遷移（次へ / 戻る） ---

    /** Desktop でも冒頭で受け取り方を選ぶ。「設定元にする」で接続ページへ進み、端末名との間を次へ/戻るで往復する。 */
    @Test
    fun desktopNextAndBackNavigateBetweenPages() = runComposeUiTest {
        val controller = SettingsController(ConfigRepository(MapSettings()))
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_SOURCE_BE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()

        onNodeWithTag("wizard-settings-token").performTextReplacement("tk")
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        onNodeWithTag("wizard-settings-deviceName").assertIsDisplayed()

        onNodeWithTag(TAG_WIZARD_BACK).performClick()
        onNodeWithTag("wizard-settings-host").assertIsDisplayed()
    }

    /** 完了条件を満たすまで「次へ」は無効で、条件を満たすと有効になる（接続ページのトークン入力）。 */
    @Test
    fun nextDisabledUntilPageComplete() = runComposeUiTest {
        val controller = SettingsController(ConfigRepository(MapSettings()))
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_SOURCE_BE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()

        onNodeWithTag(TAG_WIZARD_NEXT).assertIsNotEnabled()
        onNodeWithTag("wizard-settings-token").performTextReplacement("tk")
        onNodeWithTag(TAG_WIZARD_NEXT).assertIsEnabled()
    }

    /** scrollbarContent スロットに現在のスクロール状態が渡され、描画される（Desktop 用スクロールバーの注入経路）。 */
    @Test
    fun scrollbarContentSlotIsInvoked() = runComposeUiTest {
        val controller = SettingsController(ConfigRepository(MapSettings()))
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
                scrollbarContent = {
                    Text(text = "scrollbar", modifier = Modifier.testTag(SCROLLBAR_SLOT_TAG))
                },
            )
        }

        onNodeWithTag(SCROLLBAR_SLOT_TAG).assertIsDisplayed()
    }

    // --- 選択ページの即時保存 ---

    /** 自動転送 2 択の「自動転送する」で sendEnabled=true、「転送しない」で sendEnabled=false が即座に保存される。 */
    @Test
    fun choosingForwardPersistsSendEnabledImmediately() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        repo.save(pairedConfig())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_ROLE_SEND).performClick()
        assertEquals(true, repo.load().sendEnabled)

        onNodeWithTag(TAG_WIZARD_ROLE_RECEIVE).performClick()
        assertEquals(false, repo.load().sendEnabled)
    }

    /** 「自動転送する」を選ぶと、SMS 直接受信トグルの下に理由の説明文が表示される。 */
    @Test
    fun choosingForwardShowsSmsDirectReceiveDescription() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        repo.save(pairedConfig())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_ROLE_SEND).performClick()
        onNodeWithText(SMS_DIRECT_RECEIVE_DESCRIPTION).assertIsDisplayed()
    }

    /**
     * SMS 権限ページは IN_PAGE モードで説明文を省く一般則の例外で、遷移先のアプリ情報画面だけでは
     * 分からない操作手順（権限→SMS の選択）を説明文として表示する。
     */
    @Test
    fun smsPermissionPageShowsGuidanceDescription() = runComposeUiTest {
        val guidance = "アプリ情報画面が開きます。「権限」から「SMS」を選んで許可に変更し、この画面に戻ってください。"
        val repo = ConfigRepository(MapSettings())
        repo.save(pairedConfig())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = FakeProvider(
                    listOf(
                        SetupItemUi(
                            id = WizardFlow.ITEM_NLS,
                            title = "通知へのアクセス",
                            description = null,
                            status = SetupStatus.DONE,
                            statusDetail = null,
                            action = SetupAction(label = "権限を許可", run = {}),
                        ),
                        SetupItemUi(
                            id = WizardFlow.ITEM_SELF_BATTERY,
                            title = "バッテリー最適化の除外",
                            description = null,
                            status = SetupStatus.DONE,
                            statusDetail = null,
                            action = SetupAction(label = "設定を開く", run = {}),
                        ),
                        SetupItemUi(
                            id = WizardFlow.ITEM_SMS,
                            title = "SMS の受信",
                            description = guidance,
                            status = SetupStatus.TODO,
                            statusDetail = null,
                            action = SetupAction(label = "設定を開く", run = {}),
                        ),
                    ),
                ),
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_ROLE_SEND).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知の自動転送 → 通知へのアクセス
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知へのアクセス → バッテリー最適化の除外
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // バッテリー最適化の除外 → SMS の受信
        onNodeWithText(guidance).assertIsDisplayed()
    }

    /**
     * A2a（QR 取り込み）ページを実際に合成しても落ちない（外側スクロール内へ埋め込む中身が
     * 二重スクロールにならないことの回帰）。JOIN を選んで次へ進み、取り込み欄が表示される。
     */
    @Test
    fun qrImportPageComposesWithoutNestedScrollCrash() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
                importController = PairingImportController(repo),
                onRequestScan = { onResult -> onResult(null) },
            )
        }

        onNodeWithTag(TAG_WIZARD_SOURCE_JOIN).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        onNodeWithTag(TAG_PAIRING_MANUAL_INPUT).assertIsDisplayed()
    }

    /** A1 で「設定元にする」を選ぶと分岐が切り替わり、「次へ」で接続入力ページに入る。 */
    @Test
    fun choosingBeSourceBranchesToConnectionPage() = runComposeUiTest {
        val controller = SettingsController(ConfigRepository(MapSettings()))
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_SOURCE_BE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        onNodeWithTag("wizard-settings-host").assertIsDisplayed()
    }

    /** Desktop caps で「QR で参加」を選ぶと、貼り付け取り込み欄（カメラ無し）へ遷移する。 */
    @Test
    fun desktopSourceJoinBranchesToPasteImport() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
                importController = PairingImportController(repo),
            )
        }

        onNodeWithTag(TAG_WIZARD_SOURCE_JOIN).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        onNodeWithTag(TAG_PAIRING_MANUAL_INPUT).assertIsDisplayed()
    }

    // --- 再入時 firstIncompletePage ---

    /** 取得済みで自動転送が未回答なら、再入時は自動転送ページ（2 択）から始まる。 */
    @Test
    fun reentryStartsAtForwardPageWhenPairedButForwardUnanswered() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        repo.save(pairedConfig())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_ROLE_SEND).assertIsDisplayed()
        onNodeWithTag(TAG_WIZARD_ROLE_RECEIVE).assertIsDisplayed()
    }

    // --- skippable ---

    /** skippable ページは「あとで設定する」で機能説明つきの確認を挟み、確認で完了ページへ進む。 */
    @Test
    fun skippablePageConfirmsWithFunctionalWordingThenAdvances() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        repo.save(readyForSendConfig())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(listOf(autostartItem(SetupStatus.TODO))),
                healthChecker = emptyHealthChecker,
                onClose = {},
            )
        }

        // 自動起動ページ（D5, skippable）に着地している。
        onNodeWithTag(TAG_WIZARD_SKIP).assertIsDisplayed()
        onNodeWithTag(TAG_WIZARD_SKIP).performClick()

        // スキップ確認は「何ができなくなるか」を機能で説明する（内部状態ベースの説明はしない）。
        onNodeWithText("この設定を飛ばすと、サインイン後すぐには受信を始められないことがあります。").assertIsDisplayed()

        onNodeWithTag(TAG_WIZARD_SKIP_CONFIRM).performClick()
        onNodeWithTag(TAG_WIZARD_TIMELINE).assertIsDisplayed()
    }

    /**
     * Google Play 開発者サービスの無い端末でも受信の手順で行き止まりにならない。FCM の購読は未確認のまま「次へ」で進め、
     * 受信テスト（ボタンが無い）は「次へ」が無効なまま「あとで設定する」で飛ばして完了ページへ着く。
     */
    @Test
    fun noPlayServicesDeviceWalksReceivePagesToDone() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        repo.save(pairedConfig())
        val controller = SettingsController(repo)
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = FakeProvider(
                    listOf(postNotificationsDone) + receiveItems(FcmSetupState.NO_PLAY_SERVICES, SelfTestStatus.NotRun),
                ),
                healthChecker = emptyHealthChecker,
                onClose = {},
            )
        }

        onNodeWithTag(TAG_WIZARD_ROLE_RECEIVE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知の自動転送 → 通知の表示
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知の表示 → FCM の購読
        onNodeWithTag(TAG_WIZARD_TITLE).assertTextEquals("FCM の購読")
        onNodeWithTag(TAG_WIZARD_NEXT).assertIsEnabled()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // FCM の購読 → 受信テスト
        onNodeWithTag(TAG_WIZARD_TITLE).assertTextEquals("受信テスト")
        onNodeWithTag(TAG_WIZARD_NEXT).assertIsNotEnabled()
        onAllNodesWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").assertCountEquals(0)

        onNodeWithTag(TAG_WIZARD_SKIP).performClick()
        onNodeWithText("この設定を飛ばすと、本当に受信できるかを確認しないまま進みます。").assertIsDisplayed()
        onNodeWithTag(TAG_WIZARD_SKIP_CONFIRM).performClick()
        onNodeWithTag(TAG_WIZARD_TIMELINE).assertIsDisplayed()
    }

    /**
     * 前のページで保存した設定が FCM の購読の状態を変えたら、そのページへ移ったときに読み直して反映する。
     * 端末名を入れる前は設定なし（前提未達）、入れたあとは購読済みになる供給元で、「転送しない」の経路を進むと、
     * FCM の購読のページで「次へ」が有効になる。
     */
    @Test
    fun fcmPageReloadsItemsChangedBySettingsSavedOnEarlierPages() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        repo.save(pairedConfig().copy(deviceName = null))
        val controller = SettingsController(repo)
        val provider = SetupItemsProvider {
            val fcmState = if (repo.load().deviceName.isNullOrBlank()) {
                FcmSetupState.NOT_CONFIGURED
            } else {
                FcmSetupState.SUBSCRIBED
            }
            listOf(postNotificationsDone) + receiveItems(fcmState, SelfTestStatus.NotRun)
        }
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = provider,
                healthChecker = emptyHealthChecker,
            )
        }

        // 端末名が無いため、端末名のページに着地する。
        onNodeWithTag("wizard-settings-deviceName").performTextReplacement("phone-1")
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 端末名 → 通知の自動転送
        onNodeWithTag(TAG_WIZARD_ROLE_RECEIVE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知の自動転送 → 通知の表示
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知の表示 → FCM の購読

        onNodeWithTag(TAG_WIZARD_TITLE).assertTextEquals("FCM の購読")
        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.FCM_ID}").assertTextEquals("✓")
        onNodeWithTag(TAG_WIZARD_NEXT).assertIsEnabled()
    }

    /**
     * 受信テストのページで「テスト実行」を押したあと、実行中の間は操作の直後の 3 回を越えて自動再チェックを続け、
     * 合格を反映して「次へ」を有効にする。
     */
    @Test
    fun selfTestPageFollowsRunningTestUntilResult() = runComposeUiTest {
        val repo = ConfigRepository(MapSettings())
        repo.save(pairedConfig())
        val controller = SettingsController(repo)
        val provider = RunningSelfTestProvider()
        setContent {
            WizardScreen(
                caps = androidCaps,
                controller = controller,
                provider = provider,
                healthChecker = emptyHealthChecker,
            )
        }

        onNodeWithTag(TAG_WIZARD_ROLE_RECEIVE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知の自動転送 → 通知の表示
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // 通知の表示 → FCM の購読
        onNodeWithTag(TAG_WIZARD_NEXT).performClick() // FCM の購読 → 受信テスト
        onNodeWithTag(TAG_WIZARD_TITLE).assertTextEquals("受信テスト")
        onNodeWithTag("${TAG_SETUP_ACTION_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").performClick()

        repeat(FOLLOW_UP_RECHECK_MAX_COUNT + 2) { mainClock.advanceTimeBy(FOLLOW_UP_RECHECK_INTERVAL_MILLIS) }
        waitForIdle()

        onNodeWithTag("${TAG_SETUP_STATUS_PREFIX}${ReceiveSetupSteps.SELF_TEST_ID}").assertTextEquals("✓")
        onNodeWithTag(TAG_WIZARD_NEXT).assertIsEnabled()
    }

    // --- onSaved 規律 ---

    /** 編集ページの入力→「次へ」（dirty 時の保存）と、鍵作成の各操作で onSaved が呼ばれる。 */
    @Test
    fun editingNextAndKeyCreationInvokeOnSaved() = runComposeUiTest {
        val controller = SettingsController(ConfigRepository(MapSettings()))
        var savedCount = 0
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
                onSaved = { savedCount++ },
            )
        }

        // 冒頭の受け取り方で「設定元にする」を選び、接続ページへ進む（選択自体は保存契機にしない）。
        onNodeWithTag(TAG_WIZARD_SOURCE_BE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        assertEquals(0, savedCount)

        // 接続ページ: 入力して「次へ」で保存契機が 1 回。
        onNodeWithTag("wizard-settings-token").performTextReplacement("tk")
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        assertEquals(1, savedCount)

        // 端末名ページ: 入力して「次へ」で保存契機が 1 回。
        onNodeWithTag("wizard-settings-deviceName").performTextReplacement("desktop-1")
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        assertEquals(2, savedCount)

        // 共有鍵ページ: 「鍵を作る」で保存契機が 1 回。
        onNodeWithTag(TAG_WIZARD_ROTATE).performClick()
        assertEquals(3, savedCount)
    }

    /** ページを表示しただけ（編集・操作なし）では onSaved は呼ばれない。 */
    @Test
    fun displayingPageWithoutActionDoesNotInvokeOnSaved() = runComposeUiTest {
        val controller = SettingsController(ConfigRepository(MapSettings()))
        var savedCount = 0
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
                onSaved = { savedCount++ },
            )
        }

        // 受け取り方の選択と次への遷移だけでは（編集していないため）保存契機は生じない。
        onNodeWithTag(TAG_WIZARD_SOURCE_BE).performClick()
        onNodeWithTag(TAG_WIZARD_NEXT).performClick()
        onNodeWithTag("wizard-settings-host").assertIsDisplayed()
        assertEquals(0, savedCount)
    }

    // --- 閉じる ---

    /** ヘッダの「閉じる」で onClose が呼ばれる。 */
    @Test
    fun closeInvokesOnClose() = runComposeUiTest {
        val controller = SettingsController(ConfigRepository(MapSettings()))
        var closed = false
        setContent {
            WizardScreen(
                caps = desktopCaps,
                controller = controller,
                provider = FakeProvider(),
                healthChecker = emptyHealthChecker,
                onClose = { closed = true },
            )
        }

        onNodeWithTag(TAG_WIZARD_CLOSE).performClick()
        assertTrue(closed)
    }

    private companion object {
        const val SCROLLBAR_SLOT_TAG = "scrollbar-slot"

        /** 受信テストを走らせたあと実行中を返し続ける読み込みの回数。操作の直後に必ず行う 3 回の自動再チェックを越える。 */
        const val RUNNING_LOADS = 6
    }
}
