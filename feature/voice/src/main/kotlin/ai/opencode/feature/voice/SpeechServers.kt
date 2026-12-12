package ai.opencode.feature.voice

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeTransport
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request

@Serializable
data class SpeechServer(
    val id: String,
    val name: String = "",
    val address: String,
) {
    val baseURL: String get() = address.trim().trimEnd('/')

    val title: String
        get() = name.trim().ifEmpty {
            baseURL.removePrefix("https://").removePrefix("http://").trimEnd('/')
        }

    val isUsable: Boolean get() = baseURL.startsWith("http://") || baseURL.startsWith("https://")

    fun speechURL(): String? = if (baseURL.isEmpty()) null else "$baseURL/v1/audio/speech"

    fun voicesURL(): String? = if (baseURL.isEmpty()) null else "$baseURL/v1/audio/voices"
}

@Serializable
data class SpeechVoice(
    val id: String,
    val name: String = "",
    val style: String = "",
    val gender: String = "",
    val language: String = "",
) {
    val title: String get() = name.trim().ifEmpty { id }

    val summary: String
        get() = listOf(style, gender, language)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" · ")

    val previewPrompt: String get() = "Hi, I’m $title. Ready when you are."
}

@Serializable
sealed interface SpeechVoiceList {
    @Serializable
    data class Listed(override val voices: List<SpeechVoice>, val defaultVoice: String? = null) : SpeechVoiceList

    @Serializable
    data object NoAnswer : SpeechVoiceList

    val voices: List<SpeechVoice> get() = (this as? Listed)?.voices.orEmpty()
}

class SpeechVoicesClient(val voices: suspend (SpeechServer) -> SpeechVoiceList) {
    companion object Key : DependencyKey<SpeechVoicesClient> {
        override val liveValue: SpeechVoicesClient by lazy { makeLive() }

        override val testValue: SpeechVoicesClient = SpeechVoicesClient { SpeechVoiceList.NoAnswer }

        fun makeLive(
            send: suspend (Request) -> VoiceHttpResponse = { request ->
                dependency(OpenCodeTransport).request.withVoiceTimeout(SpeechVoices.timeoutSeconds).voiceSend(request)
            },
        ): SpeechVoicesClient = SpeechVoicesClient { server ->
            val url = server.voicesURL() ?: return@SpeechVoicesClient SpeechVoiceList.NoAnswer
            val response = try {
                send(Request.Builder().url(url).get().build())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@SpeechVoicesClient SpeechVoiceList.NoAnswer
            }
            if (response.statusCode !in 200..<300) {
                SpeechVoiceList.NoAnswer
            } else {
                SpeechVoices.parse(response.body.decodeToString())
            }
        }
    }
}

object SpeechVoices {
    const val timeoutSeconds = 8L

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(body: String): SpeechVoiceList {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return SpeechVoiceList.NoAnswer
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> root["voices"] as? JsonArray ?: root["data"] as? JsonArray
            else -> null
        } ?: return SpeechVoiceList.NoAnswer
        val default = (root as? JsonObject)?.string("default_voice")
        val voices = array.mapNotNull { element ->
            when (element) {
                is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { SpeechVoice(id = it) }
                is JsonObject -> element.string("id")?.let { id ->
                    SpeechVoice(
                        id = id,
                        name = element.string("name") ?: element.string("display_name") ?: "",
                        style = element.string("style") ?: element.string("category") ?: "",
                        gender = element.string("gender") ?: "",
                        language = element.string("language") ?: "",
                    )
                }
                else -> null
            }
        }.distinctBy { it.id }
        return SpeechVoiceList.Listed(voices, default?.takeIf { it.isNotEmpty() })
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

object SpeechServers {
    const val legacyID = "speech-server"

    fun saved(): List<SpeechServer> {
        val stored = shared(VoiceSharedKeys.speechServers).value
        if (stored.isNotEmpty()) return stored
        val legacy = shared(SharedKeys.voiceSpeechServer).value.trim()
        return if (legacy.isEmpty()) emptyList() else listOf(SpeechServer(id = legacyID, address = legacy))
    }

    fun active(): SpeechServer? {
        val servers = saved()
        if (servers.isEmpty()) return null
        val id = shared(VoiceSharedKeys.speechServerID).value
        return servers.firstOrNull { it.id == id } ?: servers.first()
    }

    fun isConfigured(): Boolean = active()?.isUsable == true

    fun isConfigured(servers: List<SpeechServer>, selectedID: String, legacyAddress: String): Boolean {
        val server = servers.firstOrNull { it.id == selectedID } ?: servers.firstOrNull()
        val address = server?.baseURL ?: legacyAddress.trim()
        return address.startsWith("http://") || address.startsWith("https://")
    }

    fun save(servers: List<SpeechServer>, selectedID: String? = null) {
        shared(VoiceSharedKeys.speechServers).set(servers)
        val wanted = selectedID ?: shared(VoiceSharedKeys.speechServerID).value
        val selected = servers.firstOrNull { it.id == wanted } ?: servers.firstOrNull()
        shared(VoiceSharedKeys.speechServerID).set(selected?.id.orEmpty())
        shared(SharedKeys.voiceSpeechServer).set(selected?.baseURL.orEmpty())
    }

    fun select(server: SpeechServer) = save(saved(), server.id)

    fun voiceID(server: SpeechServer? = active()): String {
        server ?: return ""
        shared(VoiceSharedKeys.speechVoiceByServer).value[server.id]?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val listed = shared(VoiceSharedKeys.speechVoiceListsByServer).value[server.id] as? SpeechVoiceList.Listed ?: return ""
        listed.defaultVoice?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return listed.voices.firstOrNull()?.id.orEmpty()
    }

    fun setVoice(server: SpeechServer, voiceID: String) {
        val voices = shared(VoiceSharedKeys.speechVoiceByServer)
        if (voices.value[server.id] == voiceID) return
        voices.update { it + (server.id to voiceID) }
    }

    fun rememberVoices(server: SpeechServer, answer: SpeechVoiceList) {
        shared(VoiceSharedKeys.speechVoiceListsByServer).update { it + (server.id to answer) }
    }

    fun voices(server: SpeechServer? = active()): SpeechVoiceList? =
        server?.let { shared(VoiceSharedKeys.speechVoiceListsByServer).value[it.id] }

    fun voiceTitle(server: SpeechServer? = active()): String? {
        server ?: return null
        val id = voiceID(server)
        if (id.isEmpty()) return null
        val listed = voices(server) as? SpeechVoiceList.Listed
        return listed?.voices?.firstOrNull { it.id == id }?.title ?: id
    }

    fun missingServerMessage(): String = localized(R.string.voice_error_missing_speech_server)
}
