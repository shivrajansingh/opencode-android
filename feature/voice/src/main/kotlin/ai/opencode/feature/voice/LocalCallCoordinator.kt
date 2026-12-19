package ai.opencode.feature.voice

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.asContextElement
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.shared
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.holdsPrompt
import ai.opencode.server.model.OpenCodeCompaction
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.sendPromptConfirming
import ai.opencode.server.transcriptWithContextUsageAndCursor
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Coordinates a call against a self-hosted speech server:
 * - Prefers full-duplex WebRTC audio-to-audio (`POST <server>/api/webrtc/offer`), where the server
 *   handles VAD, barge-in, accurate STT, and streaming TTS while OpenCode handles prompts/replies.
 * - Falls back to Android [SpeechRecognizer] + Kokoro `POST /v1/audio/speech` if the configured
 *   speech server does not expose the WebRTC endpoint.
 */
class LocalCallCoordinator(
    private val server: OpenCodeServer,
    private val sessionID: String,
    private val initialAtEar: Boolean = false,
    private val initialContext: LocalSessionContext? = null,
    private val recognizer: LocalSpeechRecognizer = dependency(LocalSpeechRecognizer),
    private val speech: LocalSpeechClient = dependency(LocalSpeechClient),
    private val webRtc: LocalWebRtcClient = dependency(LocalWebRtcClient),
    private val voiceAudio: VoiceAudioClient = dependency(VoiceAudioClient),
    private val openCode: OpenCodeClient = dependency(OpenCodeClient),
    private val clock: Clock = dependency(Clock),
    private val activeSpeechServer: () -> SpeechServer? = { SpeechServers.active() },
    private val activeSpeechVoice: () -> String = {
        val target = SpeechServers.active()
        SpeechServers.voiceID(target).ifEmpty { shared(VoiceSharedKeys.callVoice).value.synthesizedVoice }
    },
    dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) : VoiceCallTestingCoordinator {
    private val rtcAudio = VoiceRTCAudioContext()
    private val values = DependencyValues.current.with(VoiceRTCAudioContext, rtcAudio)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + values.asContextElement())
    private val events = Channel<VoiceCallEvent>(Channel.UNLIMITED)
    private val finished = AtomicBoolean(false)
    private val turnSequence = AtomicLong(0L)
    private val claimedReplyIDs = mutableSetOf<String>()
    private var activeWaitJob: Job? = null
    private val recentCallTurns = mutableListOf<String>()
    private val explainedSessionIDs = mutableSetOf<String>()
    private var activeSessionID: String = initialContext?.sessionId?.takeIf { it.isNotBlank() } ?: sessionID
    private var sessionTitle: String = initialContext?.sessionTitle.orEmpty()
    private var directoryName: String = initialContext?.directory.orEmpty()
    private var cachedRecentMessages: List<String> = initialContext?.recentMessages.orEmpty()
    private var lastKnownRunning: Boolean? = initialContext?.isRunning
    private var muted = false
    private var atEar = initialAtEar
    private var rtcConnection: LocalWebRtcConnection? = null
    private var rtcAudioSession: VoiceAudioSession? = null

    override suspend fun checkIsFinished(): Boolean = finished.get()

    override suspend fun setAtEar(atEar: Boolean) {
        this.atEar = atEar
        runCatching { rtcAudioSession?.setAtEar(atEar) }
    }

    override suspend fun end() {
        if (!finished.compareAndSet(false, true)) return
        scope.cancel()
        withContext(NonCancellable + Dispatchers.Default) {
            runCatching { rtcConnection?.close() }
            rtcConnection = null
            runCatching { rtcAudioSession?.stop() }
            rtcAudioSession = null
            runCatching { rtcAudio.stop() }
            runCatching { recognizer.stop() }
            runCatching { speech.stop() }
        }
        events.close()
    }

    suspend fun updateSessionContext(context: LocalSessionContext) {
        if (context.sessionId.isNotBlank() && context.sessionId != activeSessionID) {
            activeSessionID = context.sessionId
        }
        if (context.sessionTitle.isNotBlank()) sessionTitle = context.sessionTitle
        if (context.directory.isNotBlank()) directoryName = context.directory
        if (context.recentMessages.isNotEmpty()) cachedRecentMessages = context.recentMessages.takeLast(10)
        if (context.isRunning != null) lastKnownRunning = context.isRunning
        val snapshot = currentSessionContext()
        runCatching { rtcConnection?.updateSessionContext(snapshot) }
    }

    suspend fun setMuted(muted: Boolean) {
        this.muted = muted
        rtcAudioSession?.let { session ->
            runCatching { session.setMuted(muted) }
            return
        }
        if (muted) runCatching { recognizer.stop() }
    }

    suspend fun start(): Flow<VoiceCallEvent> {
        val targetServer = activeSpeechServer()?.takeIf { it.isUsable }
        if (targetServer != null) {
            val voiceID = runCatching { activeSpeechVoice() }.getOrDefault("")
            val initialOfferContext = currentSessionContext()
            val connected = try {
                withDependenciesSuspending({ this[VoiceRTCAudioContext] = rtcAudio }) {
                    webRtc.open(targetServer, voiceID, initialOfferContext)
                }
            } catch (_: LocalWebRtcUnsupportedException) {
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.voice.notice("Local WebRTC failed (${error.message})")
                throw error
            }
            if (connected != null) {
                rtcConnection = connected
                try {
                    val prepared = withDependenciesSuspending({ this[VoiceRTCAudioContext] = rtcAudio }) {
                        voiceAudio.start(atEar)
                    }
                    rtcAudio.adopt(prepared)
                    val audioSession = connected.startAudio(atEar)
                    rtcAudioSession = audioSession
                    if (muted) audioSession.setMuted(true)
                    audioSession.noteConnected()
                } catch (error: Throwable) {
                    withContext(NonCancellable) { end() }
                    throw error
                }
                events.trySend(VoiceCallEvent.Connected)
                scope.launch {
                    val refreshed = snapshotSessionContext(refresh = true)
                    runCatching { connected.updateSessionContext(refreshed) }
                }
                scope.launch { runWebRtcLoop(connected, voiceID) }
                return flow {
                    try {
                        for (event in events) emit(event)
                    } finally {
                        end()
                    }
                }
            }
        }

        events.trySend(VoiceCallEvent.Connected)
        scope.launch { listenLoop() }
        return flow {
            try {
                for (event in events) emit(event)
            } finally {
                end()
            }
        }
    }

    private suspend fun runWebRtcLoop(connection: LocalWebRtcConnection, voiceID: String) {
        try {
            connection.events.collect { ev ->
                if (finished.get()) return@collect
                when (ev) {
                    is LocalWebRtcEvent.UserTranscript -> {
                        if (isTrivialNoiseTranscript(ev.text)) {
                            AppLog.voice.notice("Local WebRTC ignored trivial transcript (${ev.text.length} chars)")
                            return@collect
                        }
                        AppLog.voice.notice("Local WebRTC heard ${ev.text.length} characters")
                        val id = "webrtc-${ev.text.hashCode()}-${System.nanoTime()}"
                        events.trySend(VoiceCallEvent.UserSpeechStarted)
                        events.trySend(VoiceCallEvent.UserTranscript(id, ev.text, final = true))
                        val targetSessionID = activeSessionID
                        val myTurnSeq = turnSequence.incrementAndGet()
                        activeWaitJob?.cancel()
                        val before = assistantIDs(targetSessionID) + claimedReplyIDs
                        activeWaitJob = scope.launch {
                            handleWebRtcTurn(connection, targetSessionID, ev.text, voiceID, before, myTurnSeq)
                        }
                    }
                    is LocalWebRtcEvent.DirectReply -> {
                        // Condition 1: orchestrator already answered from session history or simple discussion;
                        // update captions and local history without invoking OpenCode main agent.
                        if (ev.cleanedText.isNotBlank()) {
                            val id = "webrtc-direct-${ev.cleanedText.hashCode()}-${System.nanoTime()}"
                            events.trySend(VoiceCallEvent.UserSpeechStarted)
                            events.trySend(VoiceCallEvent.UserTranscript(id, ev.cleanedText, final = true))
                            recordTurn("user", ev.cleanedText, includeInSessionCache = true)
                        }
                        recordTurn("assistant", ev.reply, includeInSessionCache = true)
                        events.trySend(VoiceCallEvent.AssistantDelta(null, ev.reply))
                        events.trySend(VoiceCallEvent.AssistantDone(null, ev.reply))
                    }
                    is LocalWebRtcEvent.EngagementText -> {
                        recordTurn("assistant", ev.text)
                        events.trySend(VoiceCallEvent.AssistantDelta(null, ev.text))
                        events.trySend(VoiceCallEvent.AssistantDone(null, ev.text))
                    }
                    is LocalWebRtcEvent.TtsDone -> {
                        events.trySend(VoiceCallEvent.AssistantPlaybackFinished)
                    }
                    is LocalWebRtcEvent.BargeIn -> {
                        runCatching { rtcAudioSession?.flush() }
                        events.trySend(VoiceCallEvent.AssistantPlaybackFinished)
                    }
                    is LocalWebRtcEvent.LinkQuality -> {
                        events.trySend(VoiceCallEvent.ConnectionPoor(ev.poor))
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!finished.get()) {
                AppLog.voice.notice("Local WebRTC event loop ended: ${error.message}")
                events.trySend(VoiceCallEvent.ServiceError(error.message ?: "WebRTC connection lost"))
            }
        } finally {
            end()
        }
    }

    private suspend fun handleWebRtcTurn(
        connection: LocalWebRtcConnection,
        targetSessionID: String,
        heard: String,
        voiceID: String,
        before: Set<String>,
        turnSeq: Long,
    ) {
        val handoffPrompt = formatHandoffPrompt(targetSessionID, heard)
        recordTurn("user", heard)
        try {
            openCode.sendPromptConfirming(server, targetSessionID, handoffPrompt, OpenCodeDelivery.Queue)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.voice.notice("Local WebRTC send failed for $targetSessionID: ${error.message}")
            events.trySend(VoiceCallEvent.ServiceError(error.message ?: "Failed to send prompt to OpenCode"))
            return
        }
        AppLog.voice.notice("Local WebRTC prompt sent")
        if (turnSequence.get() != turnSeq || finished.get()) return

        val reply = awaitReply(before, targetSessionID)
        if (reply.isBlank() || finished.get() || turnSequence.get() != turnSeq) return
        recordTurn("assistant", reply, includeInSessionCache = true)
        runCatching { connection.speak(reply, voiceID, currentSessionContext()) }.onFailure { err ->
            AppLog.voice.notice("Local WebRTC speak failed: ${err.message}")
        }
        events.trySend(VoiceCallEvent.AssistantDelta(null, reply))
        events.trySend(VoiceCallEvent.AssistantDone(null, reply))
    }

    private suspend fun listenLoop() {
        while (!finished.get() && coroutineContext[Job]!!.isActive) {
            if (muted) {
                clock.sleep(300.milliseconds)
                continue
            }
            val heard = try {
                turn()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                clock.sleep(600.milliseconds)
                continue
            }
            if (heard.isBlank() || finished.get()) continue
            AppLog.voice.notice("Local call heard ${heard.length} characters")
            val id = "local-${heard.hashCode()}"
            events.trySend(VoiceCallEvent.UserSpeechStarted)
            events.trySend(VoiceCallEvent.UserTranscript(id, heard, final = true))
            val targetSessionID = activeSessionID
            val before = assistantIDs(targetSessionID)
            val handoffPrompt = formatHandoffPrompt(targetSessionID, heard)
            recordTurn("user", heard)
            try {
                openCode.sendPromptConfirming(server, targetSessionID, handoffPrompt, OpenCodeDelivery.Queue)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.voice.notice("Local call send failed for $targetSessionID: ${error.message}")
                events.trySend(VoiceCallEvent.ServiceError(VoiceRoute.Reason.MissingPhoneKey(VoiceEngine.realtime).message))
                continue
            }
            AppLog.voice.notice("Local call prompt sent")
            val reply = awaitReply(before, targetSessionID)
            if (reply.isBlank() || finished.get()) continue
            events.trySend(VoiceCallEvent.AssistantDelta(null, reply))
            events.trySend(VoiceCallEvent.AssistantDone(null, reply))
            val spoken = try {
                speech.speak(reply)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.voice.notice("Local call speech failed: ${error.message}")
                false
            }
            events.trySend(VoiceCallEvent.AssistantPlaybackFinished)
            if (!spoken) events.trySend(VoiceCallEvent.ServiceError(LocalSpeechError.Failed.message ?: ""))
        }
    }

    /** One utterance: the recognizer's final words, or empty when nothing was understood. */
    private suspend fun turn(): String {
        val result = CompletableDeferred<String>()
        recognizer.listen(
            onFinal = { text -> if (!result.isCompleted) result.complete(text) },
            onFailure = { if (!result.isCompleted) result.complete("") },
        )
        val text = result.await()
        recognizer.stop()
        return text.trim()
    }

    private suspend fun awaitReply(before: Set<String>, targetSessionID: String = activeSessionID): String {
        var last = ""
        var stable = 0L
        var pending = 0L
        var unreadable = 0L
        while (!finished.get()) {
            clock.sleep(pollInterval)
            val items = try {
                openCode.transcriptWithContextUsageAndCursor(server, targetSessionID, 20).items
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.voice.notice("Local call reply read failed: ${error.message}")
                unreadable = if (sessionRunning(targetSessionID)) 0 else unreadable + pollInterval.inWholeMilliseconds
                if (unreadable >= unreadableLimit.inWholeMilliseconds) return ""
                continue
            }
            unreadable = 0
            val replies = items
                .filterIsInstance<OpenCodeTranscriptItem.AssistantMarkdown>()
                .filter { it.id !in before && it.id !in claimedReplyIDs && !it.inProgress }
            val text = replies.joinToString("\n\n") { it.text }.trim()
            if (stillWorking(items) || sessionRunning(targetSessionID)) {
                last = ""
                stable = 0
                pending = 0
                continue
            }
            if (text.isBlank()) {
                pending += pollInterval.inWholeMilliseconds
                if (pending >= pendingLimit.inWholeMilliseconds) return ""
                continue
            }
            pending = 0
            stable = if (text == last) stable + pollInterval.inWholeMilliseconds else 0
            last = text
            if (stable >= replySettle.inWholeMilliseconds) {
                replies.forEach { claimedReplyIDs += it.id }
                AppLog.voice.notice("Local call reply ${text.length} characters")
                return text
            }
        }
        return ""
    }

    private fun stillWorking(items: List<OpenCodeTranscriptItem>): Boolean = transcriptShowsWork(items)

    private suspend fun sessionRunning(targetSessionID: String = activeSessionID): Boolean = try {
        openCode.isSessionActive(server, targetSessionID)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private suspend fun assistantIDs(targetSessionID: String = activeSessionID): Set<String> = try {
        openCode.transcriptWithContextUsageAndCursor(server, targetSessionID, 20).items
            .filterIsInstance<OpenCodeTranscriptItem.AssistantMarkdown>().map { it.id }.toSet()
    } catch (_: Exception) {
        emptySet()
    }

    private fun recordTurn(role: String, text: String, includeInSessionCache: Boolean = false) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val entry = "$role: $cleaned"
        recentCallTurns += entry
        while (recentCallTurns.size > 12) recentCallTurns.removeAt(0)
        if (includeInSessionCache) {
            cachedRecentMessages = (cachedRecentMessages + entry).takeLast(12)
        }
    }

    private fun buildOpenCodeContextSummary(): String? {
        val parts = mutableListOf<String>()
        if (sessionTitle.isNotBlank() && directoryName.isNotBlank()) {
            parts += "Session \"$sessionTitle\" in project \"$directoryName\"."
        } else if (sessionTitle.isNotBlank()) {
            parts += "Session \"$sessionTitle\"."
        } else if (directoryName.isNotBlank()) {
            parts += "Project \"$directoryName\"."
        }
        return parts.joinToString(" ").takeIf { it.isNotBlank() }
    }

    private fun formatHandoffPrompt(targetSessionID: String, heard: String): String {
        val header = if (explainedSessionIDs.add(targetSessionID)) {
            VoiceHandoff.Header.full
        } else {
            VoiceHandoff.Header.continued
        }
        return VoiceHandoff.format(
            instruction = heard,
            transcriptDelta = recentCallTurns.takeLast(6),
            context = buildOpenCodeContextSummary(),
            header = header,
        )
    }

    private fun currentSessionContext(): LocalSessionContext = LocalSessionContext(
        sessionId = activeSessionID,
        sessionTitle = sessionTitle,
        directory = directoryName,
        recentMessages = cachedRecentMessages.takeLast(12),
        recentTurns = recentCallTurns.takeLast(12),
        isRunning = lastKnownRunning,
    )

    private suspend fun snapshotSessionContext(refresh: Boolean): LocalSessionContext {
        val targetSessionID = activeSessionID
        if (refresh) {
            try {
                val items = openCode.transcriptWithContextUsageAndCursor(server, targetSessionID, 12).items
                val formatted = VoiceWorkClient.formatRecentMessages(items, fullLatestReply = true).takeLast(8)
                if (formatted.isNotEmpty()) {
                    cachedRecentMessages = formatted
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep cached recent messages if OpenCode is momentarily unreachable.
            }
            try {
                lastKnownRunning = openCode.isSessionActive(server, targetSessionID)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Ignore transient status lookup error.
            }
        }
        return currentSessionContext()
    }

    private fun isTrivialNoiseTranscript(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length <= 1) return true
        val wordChars = trimmed.filter { it.isLetterOrDigit() }
        return wordChars.length <= 1
    }

    private companion object {
        val pollInterval = 600.milliseconds
        val pendingLimit = 15.seconds
        val replySettle = 1_200.milliseconds
        val unreadableLimit = 2.minutes
    }
}

/** True while a tool, a compaction or a streaming message is still going. */
internal fun transcriptShowsWork(items: List<OpenCodeTranscriptItem>): Boolean = items.any { item ->
    when (item) {
        is OpenCodeTranscriptItem.Tool ->
            item.call.status == OpenCodeToolCall.Status.Running ||
                item.call.status == OpenCodeToolCall.Status.Streaming
        is OpenCodeTranscriptItem.Compaction ->
            item.info?.status == OpenCodeCompaction.Status.Running
        else -> item.isInProgressText
    }
}

/** The phone's speech recognition, behind a seam so a test can answer without a microphone. */
interface LocalSpeechRecognizer {
    companion object Key : ai.opencode.core.dependencies.DependencyKey<LocalSpeechRecognizer> {
        override val liveValue: LocalSpeechRecognizer by lazy { AndroidSpeechRecognizer() }

        override val testValue: LocalSpeechRecognizer = object : LocalSpeechRecognizer {
            override suspend fun listen(onFinal: (String) -> Unit, onFailure: () -> Unit) = onFailure()
            override suspend fun stop() = Unit
        }
    }

    /** Listens until one final sentence, or until the recognizer gives up. */
    suspend fun listen(onFinal: (String) -> Unit, onFailure: () -> Unit)

    suspend fun stop()
}

/** Android's own recognizer, on the main looper, one listen at a time. */
class AndroidSpeechRecognizer : LocalSpeechRecognizer {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    override suspend fun listen(onFinal: (String) -> Unit, onFailure: () -> Unit) {
        val context = dependency(AppContext)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        main.post {
            val engine = try {
                SpeechRecognizer.createSpeechRecognizer(context)
            } catch (_: Exception) {
                null
            }
            if (engine == null) {
                onFailure()
                return@post
            }
            recognizer = engine
            var delivered = false
            engine.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: android.os.Bundle?) {
                    if (delivered) return
                    delivered = true
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    onFinal(text)
                }

                override fun onError(error: Int) {
                    if (delivered) return
                    delivered = true
                    onFailure()
                }

                override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: android.os.Bundle?) = Unit
                override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit
            })
            try {
                engine.startListening(intent)
            } catch (_: Exception) {
                if (!delivered) {
                    delivered = true
                    onFailure()
                }
            }
        }
    }

    override suspend fun stop() {
        main.post {
            val engine = recognizer ?: return@post
            recognizer = null
            runCatching { engine.stopListening() }
            runCatching { engine.cancel() }
            runCatching { engine.destroy() }
        }
    }
}
