package to.sava.peranta.android

import to.sava.peranta.receive.PollCursor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * カーソルの保存形式（[encodePollCursor]・[decodePollCursor]、§3.2「FCM 経由」・§11）が、id か時刻かを型のまま
 * 往復させ、壊れた値・形の合わない値を無いものとして扱うことを検証する。
 */
class PollCursorCodecTest {

    private val topic = "upAbc123def456"

    /** メッセージ id の位置も時刻の位置も、保存して読み戻すと同じ位置になる。 */
    @Test
    fun roundTripsBothKinds() {
        listOf(
            PollCursor.AfterMessage(topic, "Ab3dE6gH9jK2"),
            PollCursor.FromTime(topic, 1_764_000_000L),
        ).forEach { cursor ->
            assertEquals(cursor, decodePollCursor(encodePollCursor(cursor)), "cursor=$cursor")
        }
    }

    /** 位置の種類は値の形から推測しない。数字だけの id も id として読み戻す。 */
    @Test
    fun keepsKindOfNumericLookingId() {
        val cursor = PollCursor.AfterMessage(topic, "123456789012")

        assertEquals(cursor, decodePollCursor(encodePollCursor(cursor)))
    }

    /** 無い値・JSON として読めない値・項目の型が違う値は、無いものとして扱う。 */
    @Test
    fun treatsMissingOrBrokenValueAsAbsent() {
        listOf(
            null,
            "",
            "not json",
            "{\"topic\":",
            "[]",
            "{\"topic\":\"$topic\",\"fromTime\":\"soon\"}",
            "{\"afterMessage\":\"Ab3dE6gH9jK2\"}",
        ).forEach { raw -> assertNull(decodePollCursor(raw), "raw=$raw") }
    }

    /** 形の合わない値（topic が空、id と時刻の両方・どちらも無い、id の形違い、正でない時刻）は、無いものとして扱う。 */
    @Test
    fun treatsMalformedCursorAsAbsent() {
        listOf(
            "{\"topic\":\"\",\"fromTime\":100}",
            "{\"topic\":\"$topic\",\"afterMessage\":\"Ab3dE6gH9jK2\",\"fromTime\":100}",
            "{\"topic\":\"$topic\"}",
            "{\"topic\":\"$topic\",\"afterMessage\":\"short\"}",
            "{\"topic\":\"$topic\",\"afterMessage\":\"Ab3dE6gH9jK!\"}",
            "{\"topic\":\"$topic\",\"fromTime\":0}",
            "{\"topic\":\"$topic\",\"fromTime\":-5}",
        ).forEach { raw -> assertNull(decodePollCursor(raw), "raw=$raw") }
    }

    /** 知らない項目は読み飛ばし、位置はそのまま読み戻す。 */
    @Test
    fun ignoresUnknownFields() {
        val raw = "{\"topic\":\"$topic\",\"fromTime\":100,\"extra\":true}"

        assertEquals(PollCursor.FromTime(topic, 100), decodePollCursor(raw))
    }
}
