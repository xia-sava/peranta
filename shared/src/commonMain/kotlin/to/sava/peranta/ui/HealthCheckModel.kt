package to.sava.peranta.ui

/**
 * 動作チェック（§10.5）の 1 項目の状態。
 * [PASS] は要件を満たす合格、[FAILING] は未達で「直す」導線を持つ不合格、
 * [INFO] は合否を出さず案内文だけを示す情報項目（OEM 省電力・非対応環境など）、
 * [NOT_APPLICABLE] は現在の設定では対象外で画面に出さない項目を表す。
 */
enum class HealthCheckState {
    PASS,
    FAILING,
    INFO,
    NOT_APPLICABLE,
}

/**
 * 動作チェックの 1 項目（§10.5）。
 * [detail] は状態の補足や「どこを直すか」の案内文で、無ければ null。
 * [fixLabel] と [onFix] は「直す」導線で、項目ごとに文言（権限を許可 / 設定を開く / 登録する 等）を変える。
 * 両方が揃ったときだけ操作ボタンを出す。合格・情報項目や、直す手段が無い項目では null にする。
 * [fixGuidance] があると「直す」の実行前に案内ダイアログを挟み、移動先で行う操作を説明してから実行する
 * （システム設定へ飛ばすだけでは次の操作が分かりにくい項目に使う）。
 * [fixAids] は fixGuidance のダイアログ内に補助ボタンとして並べる。fixGuidance が null のときは使わない。
 * [link] は修復手段を持つ別画面への誘導で、実行系の [onFix] とは意味論が異なるため排他とする
 * （両方を指定することはできない）。
 */
data class HealthCheckItem(
    val id: String,
    val label: String,
    val state: HealthCheckState,
    val detail: String? = null,
    val fixLabel: String? = null,
    val onFix: (() -> Unit)? = null,
    val fixGuidance: String? = null,
    val fixAids: List<FixAid> = emptyList(),
    val link: HealthCheckLink? = null,
) {
    init {
        require(link == null || (fixLabel == null && onFix == null)) {
            "link と fixLabel/onFix は同時に指定できない"
        }
    }
}

/** 修復手段を持つ画面への誘導。実行系の [HealthCheckItem.onFix] と異なり done 表示・自動再チェックを伴わない。 */
data class HealthCheckLink(val label: String, val onOpen: () -> Unit)

/** 「直す」前の案内ダイアログに並べる補助操作。 */
sealed interface FixAid {
    /** 値をクリップボードへコピーする。[sensitive] はトークン等のプレビュー抑止に使う。 */
    data class Copy(val label: String, val value: String, val sensitive: Boolean = false) : FixAid

    /** 任意の操作（関連アプリの起動等）。 */
    data class Action(val label: String, val onRun: () -> Unit) : FixAid
}

/**
 * 動作チェックの項目とは別の区画に、合否を持たずに並べる計測の表示（§10.5）。項目ではないため、要確認の件数・
 * 全項目合格の案内・警告バナーの判定には入らない。[sections] は見出しごとの行、[note] は読み方の注意で、無ければ null。
 */
data class HealthReport(
    val id: String,
    val title: String,
    val sections: List<HealthReportSection>,
    val note: String? = null,
)

/** 計測の表示（[HealthReport]）の 1 区切り。[lines] は 1 行ずつの文。 */
data class HealthReportSection(val heading: String, val lines: List<String>)

/**
 * プラットフォーム依存のチェックを実行して動作チェックの項目一覧を返す（§10.5）。
 * PackageManager / UnifiedPush / PowerManager やレジストリなどの実アクセスは各プラットフォームへ隔離し、
 * commonMain の画面と集計・遷移判定は結果の [HealthCheckItem] だけを扱う。
 */
fun interface HealthChecker {
    suspend fun check(): List<HealthCheckItem>
}

/**
 * 動作チェックの結果のうち、利用者の対処を要する不合格項目（[HealthCheckState.FAILING]）の id 集合（§10.5）。
 * 情報項目（[HealthCheckState.INFO]）や対象外項目（[HealthCheckState.NOT_APPLICABLE]）は対処不要とみなし含めない。
 * タイムライン上部の警告バナーの誘導先を導く判定に使う。
 */
fun failingHealthCheckIds(items: List<HealthCheckItem>): Set<String> =
    items.filter { it.state == HealthCheckState.FAILING }.map { it.id }.toSet()

/** 「今すぐ再チェック」の結果を知らせる文の書き出し。 */
private const val HEALTH_RECHECK_DONE: String = "点検しました。"

/** 再チェックで未達が無かったときに続ける文。 */
private const val HEALTH_RECHECK_NO_PROBLEM: String = "問題はありません。"

/**
 * 「今すぐ再チェック」の結果を 1 行で伝える（§10.5）。未達（[HealthCheckState.FAILING]）と
 * 要確認（[HealthCheckState.INFO]）を合わせて数え、全項目合格の案内を出す条件と同じ見方で
 * 「問題なし」を判断する。対象外の項目は数えない。
 */
fun recheckResultMessage(items: List<HealthCheckItem>): String =
    items.count { it.state == HealthCheckState.FAILING || it.state == HealthCheckState.INFO }
        .let { unmet ->
            if (unmet == 0) {
                HEALTH_RECHECK_DONE + HEALTH_RECHECK_NO_PROBLEM
            } else {
                "${HEALTH_RECHECK_DONE}未達の項目が $unmet 件あります。"
            }
        }

/** 画面見出しのタグ。 */
const val TAG_HEALTH_TITLE: String = "health-title"

/** 「今すぐ再チェック」ボタンのタグ。 */
const val TAG_HEALTH_RECHECK: String = "health-recheck"

/** 「今すぐ再チェック」の結果を知らせる表示のタグ。 */
const val TAG_HEALTH_RECHECK_RESULT: String = "health-recheck-result"

/** チェック実行中のインジケータのタグ。 */
const val TAG_HEALTH_LOADING: String = "health-loading"

/** 全項目が合格・対象外のときに出す案内文のタグ。 */
const val TAG_HEALTH_ALL_CLEAR: String = "health-all-clear"

/** 戻るボタンのタグ。 */
const val TAG_HEALTH_BACK: String = "health-back"

/** 項目行の状態マーカーのタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_HEALTH_STATE_PREFIX: String = "health-state-"

/** 項目行の「直す」ボタンのタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_HEALTH_FIX_PREFIX: String = "health-fix-"

/** 項目行の誘導リンクボタンのタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_HEALTH_LINK_PREFIX: String = "health-link-"

/** 「直す」操作が失敗したときのエラー文のタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_HEALTH_FIX_ERROR_PREFIX: String = "health-fix-error-"

/** 「直す」操作が成功した直後の案内文のタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_HEALTH_FIX_PENDING_PREFIX: String = "health-fix-pending-"

/** 「直す」実行前の案内ダイアログの続行ボタンのタグ接頭辞（末尾に item id を付ける）。 */
const val TAG_HEALTH_FIX_GUIDANCE_OK_PREFIX: String = "health-fix-guidance-ok-"

/** 案内ダイアログの補助ボタンのタグ接頭辞（末尾に item id + "-" + インデックスを付ける）。 */
const val TAG_HEALTH_FIX_AID_PREFIX: String = "health-fix-aid-"

/** 計測の表示のタグ接頭辞（末尾に report id を付ける）。 */
const val TAG_HEALTH_REPORT_PREFIX: String = "health-report-"
