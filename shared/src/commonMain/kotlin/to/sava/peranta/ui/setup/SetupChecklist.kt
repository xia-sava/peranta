package to.sava.peranta.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** 未確認（[SetupStatus.UNKNOWN]）バッジに添える文言。 */
private const val UNKNOWN_LABEL: String = "未確認"

/**
 * [SetupChecklist] の見せ方。
 * [STANDING] は受信のセットアップ常設画面向けで、全手順を番号・タイトル・状態バッジ付きで一覧する。
 * [IN_PAGE] はウィザードの項目ページ向けの簡約表示で、番号と説明文を省いて操作に絞る。
 */
enum class SetupChecklistMode { STANDING, IN_PAGE }

/**
 * 同一の [SetupItemUi] 列を [mode] に応じた見せ方で描くチェックリスト。
 */
@Composable
fun SetupChecklist(
    items: List<SetupItemUi>,
    mode: SetupChecklistMode,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        items.forEachIndexed { index, item ->
            key(item.id) {
                SetupItemRow(item = item, number = index + 1, mode = mode)
            }
        }
    }
}

@Composable
private fun SetupItemRow(
    item: SetupItemUi,
    number: Int,
    mode: SetupChecklistMode,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("$TAG_SETUP_ITEM_PREFIX${item.id}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StatusBadge(status = item.status, modifier = Modifier.testTag("$TAG_SETUP_STATUS_PREFIX${item.id}"))
            val title = if (mode == SetupChecklistMode.STANDING) "$number. ${item.title}" else item.title
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
        }
        if (mode == SetupChecklistMode.STANDING) {
            item.description?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item.statusDetail?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item.action?.let { action ->
            OutlinedButton(
                onClick = action.run,
                modifier = Modifier.testTag("$TAG_SETUP_ACTION_PREFIX${item.id}"),
            ) {
                Text(text = action.label)
            }
        }
    }
}

/** 状態バッジ。合格 ✓ / 未達 ✗ / 未確認 ─（未確認は文言も添える）。 */
@Composable
private fun StatusBadge(status: SetupStatus, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = badgeGlyph(status),
            color = badgeColor(status),
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.titleMedium,
            modifier = modifier,
        )
        if (status == SetupStatus.UNKNOWN) {
            Text(
                text = UNKNOWN_LABEL,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/**
 * 主操作の実行後に [onActionInvoked] を続けて呼ぶよう包む。受信のセットアップ常設画面とウィザードの
 * 項目ページが、操作直後の自動再チェックのために共用する。
 */
internal fun withRecheckOnAction(items: List<SetupItemUi>, onActionInvoked: () -> Unit): List<SetupItemUi> =
    items.map { item ->
        item.copy(
            action = item.action?.let { action ->
                action.copy(run = { action.run(); onActionInvoked() })
            },
        )
    }

/** 状態を表すマーカー記号。合格 ✓ / 未達 ✗ / 未確認 ─。 */
private fun badgeGlyph(status: SetupStatus): String = when (status) {
    SetupStatus.DONE -> "✓"
    SetupStatus.TODO -> "✗"
    SetupStatus.BLOCKED -> "✗"
    SetupStatus.UNKNOWN -> "─"
}

@Composable
private fun badgeColor(status: SetupStatus): Color = when (status) {
    SetupStatus.DONE -> MaterialTheme.colorScheme.primary
    SetupStatus.TODO -> MaterialTheme.colorScheme.error
    SetupStatus.BLOCKED -> MaterialTheme.colorScheme.error
    SetupStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** 項目行コンテナのタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_SETUP_ITEM_PREFIX: String = "setup-item-"

/** 状態バッジのタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_SETUP_STATUS_PREFIX: String = "setup-status-"

/** 主操作ボタンのタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_SETUP_ACTION_PREFIX: String = "setup-action-"
