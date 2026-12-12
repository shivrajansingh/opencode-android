package ai.opencode.feature.voice

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import kotlinx.serialization.json.Json
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SpeechServersTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun readsKokoroVoicesThatAreOnlyIDs() {
        val answer = SpeechVoices.parse("""{"provider":"openrouter","default_voice":"noelle","voices":["nadine","bram"]}""")

        assertTrue(answer is SpeechVoiceList.Listed)
        assertEquals(listOf("nadine", "bram"), answer.voices.map { it.id })
        assertEquals("noelle", (answer as SpeechVoiceList.Listed).defaultVoice)
    }

    @Test fun readsVoicesThatCarryNamesAndStyles() {
        val answer = SpeechVoices.parse(
            """{"default_voice":"a000","voices":[{"id":"a000","name":"Ava","style":"Assistant","gender":"female"},{"id":"am6","name":"Milo","style":"Assistant","gender":"male"}]}""",
        )

        assertEquals(listOf("Ava", "Milo"), answer.voices.map { it.title })
        assertEquals("Assistant · female", answer.voices.first().summary)
    }

    @Test fun anAnswerThatIsNotVoicesSaysNothing() {
        assertEquals(SpeechVoiceList.NoAnswer, SpeechVoices.parse("<html>nope</html>"))
        assertEquals(SpeechVoiceList.NoAnswer, SpeechVoices.parse("""{"error":"no"}"""))
    }

    @Test fun aSingleSpeechServerFromBeforeBecomesTheFirstSaved() {
        shared(SharedKeys.voiceSpeechServer).set("https://kokoro.example.com")

        val saved = SpeechServers.saved()

        assertEquals(1, saved.size)
        assertEquals(SpeechServers.legacyID, saved.first().id)
        assertEquals("https://kokoro.example.com", SpeechServers.active()?.baseURL)
    }

    @Test fun savingServersKeepsThePickAndPointsCallsAtIt() {
        val home = SpeechServer(id = "home", name = "Home", address = "http://127.0.0.1:8880")
        val studio = SpeechServer(id = "studio", name = "Studio", address = "http://studio.local:8880")

        SpeechServers.save(listOf(home, studio), selectedID = studio.id)

        assertEquals(listOf(home, studio), SpeechServers.saved())
        assertEquals(studio, SpeechServers.active())
        assertEquals("http://studio.local:8880", shared(SharedKeys.voiceSpeechServer).value)
    }

    @Test fun removingThePickedServerFallsBackToTheFirst() {
        val home = SpeechServer(id = "home", address = "http://127.0.0.1:8880")
        val studio = SpeechServer(id = "studio", address = "http://studio.local:8880")
        SpeechServers.save(listOf(home, studio), selectedID = studio.id)

        SpeechServers.save(listOf(home))

        assertEquals(home, SpeechServers.active())
    }

    @Test fun thePickedVoiceWinsOverTheServersDefault() {
        val server = SpeechServer(id = "home", address = "http://127.0.0.1:8880")
        SpeechServers.save(listOf(server))
        SpeechServers.rememberVoices(
            server,
            SpeechVoiceList.Listed(listOf(SpeechVoice("a000", "Ava"), SpeechVoice("am6", "Milo")), defaultVoice = "am6"),
        )

        assertEquals("am6", SpeechServers.voiceID(server))

        SpeechServers.setVoice(server, "a000")

        assertEquals("a000", SpeechServers.voiceID(server))
        assertEquals("Ava", SpeechServers.voiceTitle(server))
    }

    @Test fun aServerWithoutVoicesStillNamesTheVoiceItWasGiven() {
        val server = SpeechServer(id = "home", address = "http://127.0.0.1:8880")
        SpeechServers.save(listOf(server))
        SpeechServers.setVoice(server, "pf4")

        assertEquals("pf4", SpeechServers.voiceID(server))
        assertEquals("pf4", SpeechServers.voiceTitle(server))
    }

    @Test fun aPreviewAsksTheServerForTheVoiceInWav() {
        val server = SpeechServer(id = "home", address = "http://127.0.0.1:8880")
        val request: Request? = VoicePreviewRequest.serverRequest(server, "am6", "Hello.")

        assertEquals("http://127.0.0.1:8880/v1/audio/speech", request?.url.toString())
        assertNull(request?.header("Authorization"))
        val body = Buffer().also { requireNotNull(request?.body).writeTo(it) }.readUtf8()
        val payload = Json.decodeFromString(VoicePreviewRequest.OpenAIPayload.serializer(), body)
        assertEquals("am6", payload.voice)
        assertEquals("wav", payload.response_format)
        assertEquals("Hello.", payload.input)
    }
}
