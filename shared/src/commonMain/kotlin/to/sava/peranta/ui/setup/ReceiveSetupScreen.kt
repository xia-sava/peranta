package to.sava.peranta.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** 画面冒頭の説明文（未達でも操作を妨げず、いつでも設定できる旨を示す）。 */
private const val RECEIVE_SETUP_DESCRIPTION: String =
    "他の端末から届く通知を受け取るための設定です。上から順に確認してください。" +
        "未達の手順もいつでも設定できます。"

/**
 * 受信のセットアップ常設画面。[provider] が返す手順を [SetupChecklist] の常設モードで描き、
 * 状態に依らず同じ位置に同じ道具（コピーチップ・主操作）を置く。
 *
 * [externalRefreshKey] が変わると再読込する。Android は画面復帰（ON_RESUME）ごとにこの値を進め、
 * 他の画面から戻った直後の状態を反映する。手順内の操作を実行したあとと、動いている手順（実行中の受信テスト・
 * 依頼中の FCM の購読）を見つけたときは、非同期に反映される状態を追って自動再チェックする（[SetupRecheck]）。
 * [onCopyText] はコピーチップで使うコピー処理で、null なら端末のクリップボードへフォールバックする。
 * [receiveEndpoint] が非 null のときは説明文の下に受信エンドポイントを表示する。
 * [showHeader] が false のときは画面見出し行（タイトルと「戻る」）を出さない。外側のアプリバーが
 * 見出しと戻る導線を持つ埋め込み利用で使い、既定の true では従来どおり見出しつきの単独画面として振る舞う。
 */
@Composable
fun ReceiveSetupScreen(
    provider: SetupItemsProvider,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    externalRefreshKey: Int = 0,
    onCopyText: ((text: String, sensitive: Boolean) -> Unit)? = null,
    receiveEndpoint: String? = null,
    showHeader: Boolean = true,
) {
    val recheck = remember { SetupRecheck() }
    var items by remember { mutableStateOf<List<SetupItemUi>?>(null) }

    LaunchedEffect(externalRefreshKey, recheck.refreshTick) {
        items = recheck.load(provider)
    }

    // 操作の結果が非同期に反映される手順（FCM の購読・受信テスト）を追いかけて再チェックする。
    LaunchedEffect(recheck.followUp) {
        recheck.followUp?.let { current -> recheck.advance(current) { items } }
    }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (showHeader) {
                Header(onBack = onBack)
            }
            Text(
                text = RECEIVE_SETUP_DESCRIPTION,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (receiveEndpoint != null) {
                Text(
                    text = "受信エンドポイント: $receiveEndpoint",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(TAG_RECEIVE_SETUP_ENDPOINT),
                )
            }

            val loaded = items
            if (loaded == null) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.testTag(TAG_RECEIVE_SETUP_LOADING))
                }
            } else {
                SetupChecklist(
                    items = withRecheckOnAction(loaded, recheck::onActionInvoked),
                    mode = SetupChecklistMode.STANDING,
                    onCopyText = onCopyText,
                )
            }

            OutlinedButton(
                onClick = recheck::recheck,
                modifier = Modifier.testTag(TAG_RECEIVE_SETUP_RECHECK),
            ) {
                Text(text = "今すぐ再チェック")
            }
        }
    }
}

@Composable
private fun Header(onBack: (() -> Unit)?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "受信のセットアップ",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.testTag(TAG_RECEIVE_SETUP_TITLE),
        )
        if (onBack != null) {
            TextButton(onClick = onBack, modifier = Modifier.testTag(TAG_RECEIVE_SETUP_BACK)) {
                Text(text = "戻る")
            }
        }
    }
}

/** 画面タイトルのタグ。 */
const val TAG_RECEIVE_SETUP_TITLE: String = "receive-setup-title"

/** 戻る導線のタグ。 */
const val TAG_RECEIVE_SETUP_BACK: String = "receive-setup-back"

/** 受信エンドポイント表示のタグ。 */
const val TAG_RECEIVE_SETUP_ENDPOINT: String = "receive-setup-endpoint"

/** 「今すぐ再チェック」ボタンのタグ。 */
const val TAG_RECEIVE_SETUP_RECHECK: String = "receive-setup-recheck"

/** 読込中インジケータのタグ。 */
const val TAG_RECEIVE_SETUP_LOADING: String = "receive-setup-loading"
