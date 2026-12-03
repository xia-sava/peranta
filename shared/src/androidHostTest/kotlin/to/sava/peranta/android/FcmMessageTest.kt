package to.sava.peranta.android

import com.google.firebase.messaging.RemoteMessage
import to.sava.peranta.receive.FcmPriority
import to.sava.peranta.receive.PollTrigger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * ntfy が FCM で送ったメッセージの data から取りに行くきっかけを組む [pollTriggerOf]（§3.2「FCM 経由」）と、
 * 優先度のログ表記 [fcmPriorityLabel]・受信経路の計測に残す種別 [fcmPriorityOf] を検証する。
 */
class FcmMessageTest {

    private val topic = "upAbc123def456"

    private val pollRequest = mapOf(
        "id" to "Zz9Yy8Xx7Ww6",
        "time" to "1764000000",
        "event" to "poll_request",
        "topic" to topic,
        "message" to "New message",
        "poll_id" to "Ab3dE6gH9jK2",
    )

    /** poll_request からは topic・元メッセージの時刻・元メッセージの id（poll_id）をきっかけに載せる。 */
    @Test
    fun buildsTriggerFromPollRequest() {
        assertEquals(
            PollTrigger(topic = topic, messageEpochSeconds = 1_764_000_000L, messageId = "Ab3dE6gH9jK2"),
            pollTriggerOf(pollRequest),
        )
    }

    /** 本文を載せた message でも取りに行く。poll_id が無ければ、元メッセージの id は無いものとし、id では埋めない。 */
    @Test
    fun buildsTriggerFromMessageWithoutUsingId() {
        val message = pollRequest - "poll_id" + ("event" to "message")

        assertEquals(
            PollTrigger(topic = topic, messageEpochSeconds = 1_764_000_000L, messageId = null),
            pollTriggerOf(message),
        )
    }

    /** poll_request・message 以外の種類と、種類の無いメッセージでは取りに行かない。 */
    @Test
    fun ignoresOtherEvents() {
        listOf(
            pollRequest + ("event" to "keepalive"),
            pollRequest + ("event" to "open"),
            pollRequest + ("event" to ""),
            pollRequest - "event",
        ).forEach { data -> assertNull(pollTriggerOf(data), "event=${data["event"]}") }
    }

    /** 時刻が UNIX 秒の数として読めなければ、時刻は無いものとする。読めた値の正負の判断はきっかけに任せる。 */
    @Test
    fun dropsUnparsableTime() {
        listOf(
            "soon" to null,
            "" to null,
            "1764000000.5" to null,
            "0" to 0L,
            "-1" to -1L,
        ).forEach { (time, expected) ->
            assertEquals(expected, pollTriggerOf(pollRequest + ("time" to time))?.messageEpochSeconds, "time=$time")
        }
        assertNull(pollTriggerOf(pollRequest - "time")?.messageEpochSeconds)
    }

    /** topic が無い・空なら、topic は無いものとする（今の受信 topic と違うものとして扱わない）。 */
    @Test
    fun dropsMissingOrBlankTopic() {
        listOf(pollRequest - "topic", pollRequest + ("topic" to ""), pollRequest + ("topic" to " ")).forEach { data ->
            assertNull(pollTriggerOf(data)?.topic, "topic=${data["topic"]}")
        }
    }

    /** 形の合わない poll_id もそのまま渡し、形の検査はきっかけに任せる。 */
    @Test
    fun passesMalformedPollIdToTrigger() {
        val trigger = pollTriggerOf(pollRequest + ("poll_id" to "not-an-id"))

        assertEquals("not-an-id", trigger?.messageId)
    }

    /** FCM の優先度は high・normal・それ以外（unknown）の名前でログに出す。 */
    @Test
    fun labelsPriorities() {
        listOf(1 to "high", 2 to "normal", 0 to "unknown", 9 to "unknown").forEach { (priority, label) ->
            assertEquals(label, fcmPriorityLabel(priority), "priority=$priority")
        }
    }

    /** FCM の優先度は high・normal・それ以外の種別として受信経路の計測に残す。 */
    @Test
    fun mapsPrioritiesForDeliveryRecords() {
        listOf(
            RemoteMessage.PRIORITY_HIGH to FcmPriority.HIGH,
            RemoteMessage.PRIORITY_NORMAL to FcmPriority.NORMAL,
            RemoteMessage.PRIORITY_UNKNOWN to FcmPriority.UNKNOWN,
            9 to FcmPriority.UNKNOWN,
        ).forEach { (priority, expected) -> assertEquals(expected, fcmPriorityOf(priority), "priority=$priority") }
    }
}
