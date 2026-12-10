package to.sava.peranta.net

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * テスト用の [NtfyClient]。subscribe は与えた Flow をそのまま返し、publish は記録してメッセージ id を返さない（null）。
 * fetchHistory は要求（topic と since）を [historyRequests] へ記録し、[respondHistory] で積んだ応答を
 * 積んだ順に 1 つずつ返す。積んだ応答が尽きたら空を返す。
 */
class FakeNtfyClient(
    private val events: Flow<NtfyEvent> = emptyFlow(),
) : NtfyClient {

    override val connectionState: StateFlow<NtfyConnectionState> =
        MutableStateFlow(NtfyConnectionState.SUBSCRIBED).asStateFlow()

    data class Published(val topic: String, val body: String, val cache: Boolean)

    val published = mutableListOf<Published>()

    data class HistoryRequest(val topic: String, val since: String)

    val historyRequests = mutableListOf<HistoryRequest>()

    private val historyResponses = ArrayDeque<suspend () -> List<NtfyEvent>>()

    /**
     * 次の fetchHistory の応答を積む。[response] の中で例外を投げれば取得の失敗に、中断すれば応答の遅れになる。
     */
    fun respondHistory(response: suspend () -> List<NtfyEvent>) {
        historyResponses.addLast(response)
    }

    override suspend fun publish(topic: String, body: String, cache: Boolean): String? {
        published.add(Published(topic, body, cache))
        return null
    }

    override fun subscribe(topic: String): Flow<NtfyEvent> = events

    override suspend fun fetchHistory(topic: String, since: String): List<NtfyEvent> {
        historyRequests.add(HistoryRequest(topic, since))
        return historyResponses.removeFirstOrNull()?.invoke() ?: emptyList()
    }
}
