package to.sava.peranta.net

import to.sava.peranta.config.PerantaConfig

/**
 * config のスキーム・ホスト・ポートから HTTP(S) のベース URL（末尾スラッシュ無し）を組む。
 * port が null のときはスキーム既定ポート（https=443 / http=80）を使う。
 * ntfy の publish URL・自己更新の latest.json URL の双方がこの導出を共有する。
 */
fun PerantaConfig.httpBaseUrl(): String {
    val scheme = if (useTls) "https" else "http"
    val authority = port?.let { "$host:$it" } ?: host
    return "$scheme://$authority"
}

/** ntfy の topic 名の規則。FCM の topic 名の規則にも合う（§8）。 */
private val NTFY_TOPIC_NAME = Regex("^[-_A-Za-z0-9]{1,64}$")

/** [value] が ntfy の topic 名の規則（英数字・`-`・`_` の 1〜64 文字）に合うか。 */
fun isNtfyTopicName(value: String): Boolean = NTFY_TOPIC_NAME.matches(value)
