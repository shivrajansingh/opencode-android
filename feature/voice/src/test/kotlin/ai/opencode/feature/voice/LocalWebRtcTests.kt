package ai.opencode.feature.voice

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeTranscriptItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

class LocalWebRtcTests {
    private val dummyServer = OpenCodeServer(url = "http://127.0.0.1:4096", username = "", password = "")

    private class FakeWebRtcConnection : LocalWebRtcConnection {
        val incoming = Channel<LocalWebRtcEvent>(Channel.UNLIMITED)
        val spokenTexts = mutableListOf<String>()
        val engagedTexts = mutableListOf<String>()
        val contextUpdates = mutableListOf<LocalSessionContext>()
        val engageContexts = mutableListOf<LocalSessionContext?>()
        val speakContexts = mutableListOf<LocalSessionContext?>()
        var closed = false
        var mutedState = false
        var atEarState = false

        override val events: Flow<LocalWebRtcEvent> = flow {
            for (ev in incoming) emit(ev)
        }

        override suspend fun startAudio(atEar: Boolean): VoiceAudioSession {
            atEarState = atEar
            return VoiceAudioSession(
                capture = flow {},
                events = flow {},
                enqueue = { _, _ -> },
                flush = { 0 },
                setMuted = { mutedState = it },
                stop = {},
                setAtEar = { atEarState = it },
            )
        }

        override suspend fun updateSessionContext(context: LocalSessionContext) {
            contextUpdates += context
        }

        override suspend fun speak(text: String, voice: String, sessionContext: LocalSessionContext?) {
            spokenTexts += text
            speakContexts += sessionContext
        }

        override suspend fun engage(text: String, voice: String, sessionContext: LocalSessionContext?) {
            engagedTexts += text
            engageContexts += sessionContext
        }

        override suspend fun stopSpeaking() = Unit

        override suspend fun close() {
            closed = true
            incoming.close()
        }
    }

    @Test fun webRtcAudioToAudioStreamsTranscriptToOpenCodeAndSpeaksReply() = runBlocking {
        val conn = FakeWebRtcConnection()
        val prompted = CompletableDeferred<String>()
        var transcriptPhase = 0
        val openCode = OpenCodeClient.testValue.copy(
            sendDeliveredPrompt = { _, _, text, _ ->
                prompted.complete(text)
                "msg_1"
            },
            isSessionActive = { _, _ -> false },
            transcript = { _, _, _ ->
                if (transcriptPhase == 0) {
                    emptyList()
                } else {
                    listOf(
                        OpenCodeTranscriptItem.AssistantMarkdown(
                            id = "a1",
                            text = "The current folder is opencode-call.",
                            inProgress = false,
                        )
                    )
                }
            },
        )
        var capturedOfferContext: LocalSessionContext? = null
        val webRtc = LocalWebRtcClient { _, _, ctx ->
            capturedOfferContext = ctx
            conn
        }
        val audio = VoiceAudioClient(
            start = {
                VoiceAudioSession(
                    capture = flow {},
                    events = flow {},
                    enqueue = { _, _ -> },
                    flush = { 0 },
                    setMuted = {},
                    stop = {},
                )
            },
        )

        val collected = mutableListOf<VoiceCallEvent>()
        val coordinator = withDependenciesSuspending({
            this[Clock] = Clock.liveValue
            this[OpenCodeClient] = openCode
            this[LocalWebRtcClient] = webRtc
            this[VoiceAudioClient] = audio
        }) {
            LocalCallCoordinator(
                server = dummyServer,
                sessionID = "ses_1",
                initialContext = LocalSessionContext(
                    sessionId = "ses_1",
                    sessionTitle = "Voice Call Debug",
                    directory = "opencode-call",
                    recentMessages = listOf("user: previous prompt"),
                ),
                activeSpeechServer = { SpeechServer(id = "local", address = "http://192.168.1.17:8765") },
                activeSpeechVoice = { "nadine" },
            )
        }

        val collectDone = CompletableDeferred<Unit>()
        val job = launch {
            coordinator.start().collect { ev ->
                collected += ev
                if (ev is VoiceCallEvent.AssistantDone && ev.text.contains("opencode-call")) {
                    collectDone.complete(Unit)
                }
            }
        }

        conn.incoming.send(LocalWebRtcEvent.UserTranscript("Check folder name", "um check folder name"))
        val rawPrompt = prompted.await()
        val parsedHandoff = requireNotNull(VoiceHandoff.parse(rawPrompt))
        assertEquals("Check folder name", parsedHandoff.instruction)
        assertTrue(parsedHandoff.context?.contains("Voice Call Debug") == true)
        transcriptPhase = 1
        collectDone.await()
        coordinator.updateSessionContext(
            LocalSessionContext(
                sessionId = "ses_2",
                sessionTitle = "Second Session",
                directory = "opencode-android",
                recentMessages = listOf("user: fix mic"),
            ),
        )
        coordinator.setMuted(true)
        coordinator.setAtEar(true)
        coordinator.end()
        job.join()

        assertTrue(conn.mutedState)
        assertTrue(conn.atEarState)
        assertEquals("ses_1", capturedOfferContext?.sessionId)
        assertTrue(conn.engagedTexts.isEmpty())
        assertTrue(conn.contextUpdates.any { it.sessionId == "ses_2" && it.sessionTitle == "Second Session" })
        assertTrue(conn.spokenTexts.any { it.contains("opencode-call") })
        assertTrue(conn.speakContexts.lastOrNull()?.recentTurns?.any { it.contains("opencode-call") } == true)
        assertTrue(collected.any { it is VoiceCallEvent.UserTranscript && it.text == "Check folder name" })
    }

    @Test fun slowOpenCodeReplyWaitsWithoutSpeculativeEngagementAndDeduplicatesQuickTurns() = runBlocking {
        val conn = FakeWebRtcConnection()
        val prompts = mutableListOf<String>()
        var transcriptPhase = 0
        val openCode = OpenCodeClient.testValue.copy(
            sendDeliveredPrompt = { _, _, text, _ ->
                prompts += text
                "msg_${prompts.size}"
            },
            isSessionActive = { _, _ -> false },
            transcript = { _, _, _ ->
                if (transcriptPhase == 0) {
                    emptyList()
                } else {
                    listOf(
                        OpenCodeTranscriptItem.AssistantMarkdown(
                            id = "a_slow",
                            text = "Tests finished with all checks passing.",
                            inProgress = false,
                        )
                    )
                }
            },
        )
        val webRtc = LocalWebRtcClient { _, _, _ -> conn }
        val audio = VoiceAudioClient(
            start = {
                VoiceAudioSession(
                    capture = flow {},
                    events = flow {},
                    enqueue = { _, _ -> },
                    flush = { 0 },
                    setMuted = {},
                    stop = {},
                )
            },
        )
        val coordinator = withDependenciesSuspending({
            this[Clock] = Clock.liveValue
            this[OpenCodeClient] = openCode
            this[LocalWebRtcClient] = webRtc
            this[VoiceAudioClient] = audio
        }) {
            LocalCallCoordinator(
                server = dummyServer,
                sessionID = "ses_1",
                activeSpeechServer = { SpeechServer(id = "local", address = "http://192.168.1.17:8765") },
                activeSpeechVoice = { "nadine" },
            )
        }
        val collectDone = CompletableDeferred<Unit>()
        val job = launch {
            coordinator.start().collect { ev ->
                if (ev is VoiceCallEvent.AssistantDone && ev.text.contains("all checks passing")) {
                    collectDone.complete(Unit)
                }
            }
        }

        // Trivial 1-char noise must be ignored; slow replies must not trigger speculative engage speech
        conn.incoming.send(LocalWebRtcEvent.UserTranscript(".", "."))
        conn.incoming.send(LocalWebRtcEvent.UserTranscript("Run the voice suite", "uh run the voice suite"))
        kotlinx.coroutines.delay(40.milliseconds)
        conn.incoming.send(LocalWebRtcEvent.UserTranscript("and check logs", "and check logs"))
        kotlinx.coroutines.delay(250.milliseconds)
        transcriptPhase = 1
        collectDone.await()
        coordinator.end()
        job.join()

        assertEquals(2, prompts.size)
        assertTrue(conn.engagedTexts.isEmpty())
        assertEquals(1, conn.spokenTexts.size)
    }

    @Test fun directReplyFromOrchestratorUpdatesTranscriptWithoutInvokingOpenCode() = runBlocking {
        val conn = FakeWebRtcConnection()
        var openCodePromptCount = 0
        val openCode = OpenCodeClient.testValue.copy(
            sendDeliveredPrompt = { _, _, _, _ ->
                openCodePromptCount += 1
                "msg_unexpected"
            },
            isSessionActive = { _, _ -> false },
            transcript = { _, _, _ -> emptyList() },
        )
        val webRtc = LocalWebRtcClient { _, _, _ -> conn }
        val audio = VoiceAudioClient(
            start = {
                VoiceAudioSession(
                    capture = flow {},
                    events = flow {},
                    enqueue = { _, _ -> },
                    flush = { 0 },
                    setMuted = {},
                    stop = {},
                )
            },
        )
        val coordinator = withDependenciesSuspending({
            this[Clock] = Clock.liveValue
            this[OpenCodeClient] = openCode
            this[LocalWebRtcClient] = webRtc
            this[VoiceAudioClient] = audio
        }) {
            LocalCallCoordinator(
                server = dummyServer,
                sessionID = "ses_1",
                activeSpeechServer = { SpeechServer(id = "local", address = "http://192.168.1.17:8765") },
                activeSpeechVoice = { "nadine" },
            )
        }
        val collected = mutableListOf<VoiceCallEvent>()
        val directDone = CompletableDeferred<Unit>()
        val job = launch {
            coordinator.start().collect { ev ->
                collected += ev
                if (ev is VoiceCallEvent.AssistantDone && ev.text.contains("Aarav")) {
                    directDone.complete(Unit)
                }
            }
        }

        conn.incoming.send(
            LocalWebRtcEvent.DirectReply(
                cleanedText = "What was the boy's name?",
                rawText = "uh what was the boy name",
                reply = "His name was Aarav.",
            ),
        )
        directDone.await()
        coordinator.end()
        job.join()

        assertEquals(0, openCodePromptCount)
        assertTrue(collected.any { it is VoiceCallEvent.UserTranscript && it.text == "What was the boy's name?" })
        assertTrue(collected.any { it is VoiceCallEvent.AssistantDone && it.text == "His name was Aarav." })
    }

    @Test fun fallsBackToLegacyRecognizerWhenWebRtcUnsupported() = runBlocking {
        val recognizer = object : LocalSpeechRecognizer {
            var listened = false
            override suspend fun listen(onFinal: (String) -> Unit, onFailure: () -> Unit) {
                listened = true
                onFinal("")
            }
            override suspend fun stop() = Unit
        }
        val webRtc = LocalWebRtcClient { _, _ ->
            throw LocalWebRtcUnsupportedException("404")
        }
        val coordinator = withDependenciesSuspending({
            this[Clock] = Clock.liveValue
            this[LocalSpeechRecognizer] = recognizer
            this[LocalWebRtcClient] = webRtc
        }) {
            LocalCallCoordinator(
                server = dummyServer,
                sessionID = "ses_1",
                activeSpeechServer = { SpeechServer(id = "kokoro", address = "http://192.168.1.17:8880") },
                activeSpeechVoice = { "af_heart" },
            )
        }

        val job = launch { coordinator.start().collect {} }
        kotlinx.coroutines.delay(150.milliseconds)
        coordinator.end()
        job.join()

        assertTrue(recognizer.listened)
    }
}
