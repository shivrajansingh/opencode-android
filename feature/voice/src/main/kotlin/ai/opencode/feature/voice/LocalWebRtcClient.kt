package ai.opencode.feature.voice

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.log.AppLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class LocalSessionContext(
    val sessionId: String,
    val sessionTitle: String = "",
    val directory: String = "",
    val recentMessages: List<String> = emptyList(),
    val recentTurns: List<String> = emptyList(),
    val isRunning: Boolean? = null,
) {
    internal fun toJsonObject(): JsonObject = buildJsonObject {
        if (sessionId.isNotBlank()) put("sessionId", sessionId)
        if (sessionTitle.isNotBlank()) put("sessionTitle", sessionTitle)
        if (directory.isNotBlank()) put("directory", directory)
        if (recentMessages.isNotEmpty()) {
            put("recentMessages", JsonArray(recentMessages.takeLast(12).map { JsonPrimitive(it) }))
        }
        if (recentTurns.isNotEmpty()) {
            put("recentTurns", JsonArray(recentTurns.takeLast(12).map { JsonPrimitive(it) }))
        }
        isRunning?.let { put("isRunning", it) }
    }
}

sealed interface LocalWebRtcEvent {
    data class UserTranscript(val text: String, val rawText: String) : LocalWebRtcEvent
    data class DirectReply(val cleanedText: String, val rawText: String, val reply: String) : LocalWebRtcEvent
    data class EngagementText(val text: String) : LocalWebRtcEvent
    data object TtsDone : LocalWebRtcEvent
    data object BargeIn : LocalWebRtcEvent
    data class LinkQuality(val poor: Boolean) : LocalWebRtcEvent
}

class LocalWebRtcUnsupportedException(message: String) : Exception(message)

interface LocalWebRtcConnection {
    val events: Flow<LocalWebRtcEvent>
    suspend fun startAudio(atEar: Boolean): VoiceAudioSession
    suspend fun updateSessionContext(context: LocalSessionContext) = Unit
    suspend fun speak(text: String, voice: String, sessionContext: LocalSessionContext? = null)
    suspend fun engage(text: String, voice: String, sessionContext: LocalSessionContext? = null)
    suspend fun stopSpeaking()
    suspend fun close()
}

class LocalWebRtcClient(
    val connectWithContext: suspend (server: SpeechServer, voiceID: String, sessionContext: LocalSessionContext?) -> LocalWebRtcConnection,
) {
    constructor(connect: suspend (server: SpeechServer, voiceID: String) -> LocalWebRtcConnection) : this(
        connectWithContext = { server, voiceID, _ -> connect(server, voiceID) },
    )

    suspend fun open(
        server: SpeechServer,
        voiceID: String,
        sessionContext: LocalSessionContext? = null,
    ): LocalWebRtcConnection = connectWithContext(server, voiceID, sessionContext)

    companion object Key : DependencyKey<LocalWebRtcClient> {
        override val liveValue: LocalWebRtcClient by lazy { makeLive() }

        override val testValue: LocalWebRtcClient = LocalWebRtcClient { _, _ ->
            throw LocalWebRtcUnsupportedException("WebRTC disabled in unit test")
        }

        fun makeLive(): LocalWebRtcClient = LocalWebRtcClient { server, voiceID, sessionContext ->
            connectInternal(server, voiceID, sessionContext)
        }

        private suspend fun connectInternal(
            server: SpeechServer,
            voiceID: String,
            sessionContext: LocalSessionContext?,
        ): LocalWebRtcConnection {
            val offerUrl = "${server.baseURL}/api/webrtc/offer"
            val setup = VoiceRTCSetup(
                engine = "LocalWebRTC",
                request = { sdp ->
                    val payload = buildJsonObject {
                        put("sdp", sdp)
                        put("type", "offer")
                        put("mode", "client_bridge")
                        if (voiceID.isNotBlank()) put("voice", voiceID)
                        sessionContext?.let { put("sessionContext", it.toJsonObject()) }
                    }.encodedBytes()
                    Request.Builder()
                        .url(offerUrl)
                        .header("Content-Type", "application/json")
                        .post(payload.toRequestBody(voiceJsonMediaType))
                        .build()
                },
                answer = { data ->
                    val obj = VoiceWireJson.parseToJsonElement(data.decodeToString()).jsonObject
                    obj["sdp"]?.stringValue ?: throw ServerVoiceError.InvalidResponse
                },
                closeMessage = buildJsonObject { put("type", "close") }.encodedBytes(),
                startedType = "session.started",
                closedType = "session.closed",
            )
            val session = try {
                VoiceRTCSession.open(setup)
            } catch (rejected: LiveRTCRejected) {
                if (rejected.status == 404 || rejected.status == 405 || rejected.status == 501) {
                    throw LocalWebRtcUnsupportedException("Speech server does not expose WebRTC (${rejected.status})")
                }
                throw rejected
            }
            AppLog.voice.notice("Local WebRTC audio-to-audio connected to ${server.baseURL}")
            return LiveLocalWebRtcConnection(session)
        }
    }
}

private class LiveLocalWebRtcConnection(
    private val session: VoiceRTCSession,
) : LocalWebRtcConnection {
    override val events: Flow<LocalWebRtcEvent> = session.eventStream { signal ->
        when (signal) {
            is VoiceRTCSignal.LinkQuality -> LocalWebRtcEvent.LinkQuality(signal.poor)
            is VoiceRTCSignal.Audio -> null
            is VoiceRTCSignal.Message -> decodeServerEvent(signal.data)
        }
    }

    override suspend fun startAudio(atEar: Boolean): VoiceAudioSession = session.startAudio(atEar)

    override suspend fun updateSessionContext(context: LocalSessionContext) {
        val bytes = buildJsonObject {
            put("type", "session_context")
            put("sessionContext", context.toJsonObject())
        }.encodedBytes()
        session.sendJSON(bytes)
    }

    override suspend fun speak(text: String, voice: String, sessionContext: LocalSessionContext?) {
        val bytes = buildJsonObject {
            put("type", "speak")
            put("text", text)
            if (voice.isNotBlank()) put("voice", voice)
            put("summarize", true)
            sessionContext?.let { put("sessionContext", it.toJsonObject()) }
        }.encodedBytes()
        session.sendJSON(bytes)
    }

    override suspend fun engage(text: String, voice: String, sessionContext: LocalSessionContext?) {
        val bytes = buildJsonObject {
            put("type", "engage")
            put("text", text)
            if (voice.isNotBlank()) put("voice", voice)
            sessionContext?.let { put("sessionContext", it.toJsonObject()) }
        }.encodedBytes()
        session.sendJSON(bytes)
    }

    override suspend fun stopSpeaking() {
        val bytes = buildJsonObject { put("type", "stop_speaking") }.encodedBytes()
        session.sendJSON(bytes)
    }

    override suspend fun close() {
        session.close()
    }

    private fun decodeServerEvent(data: ByteArray): LocalWebRtcEvent? {
        val obj = runCatching { VoiceWireJson.parseToJsonElement(data.decodeToString()).jsonObject }.getOrNull()
            ?: return null
        return when (obj["type"]?.stringValue) {
            "user_transcript" -> {
                val text = obj["text"]?.stringValue?.trim().orEmpty()
                if (text.isEmpty()) null
                else LocalWebRtcEvent.UserTranscript(
                    text = text,
                    rawText = obj["rawText"]?.stringValue?.trim().orEmpty().ifEmpty { text },
                )
            }
            "bridge_direct_reply" -> {
                val reply = obj["text"]?.stringValue?.trim().orEmpty()
                val cleaned = obj["cleanedText"]?.stringValue?.trim().orEmpty()
                val raw = obj["rawText"]?.stringValue?.trim().orEmpty().ifEmpty { cleaned }
                if (reply.isEmpty()) null
                else LocalWebRtcEvent.DirectReply(cleanedText = cleaned, rawText = raw, reply = reply)
            }
            "engagement_text" -> {
                val text = obj["text"]?.stringValue?.trim().orEmpty()
                if (text.isEmpty()) null else LocalWebRtcEvent.EngagementText(text)
            }
            "tts_done" -> LocalWebRtcEvent.TtsDone
            "barge_in" -> LocalWebRtcEvent.BargeIn
            else -> null
        }
    }
}
