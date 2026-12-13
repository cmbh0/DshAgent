package com.simplechat.app.ui.chat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.simplechat.app.R
import com.simplechat.app.data.Res
import com.simplechat.app.data.SpeechLang
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

/** 每次按下都用独立会话。先失效再 cancel/destroy，晚到的回调不能改下一次的草稿。 */
internal class VoiceInputController(
    private val context: Context,
    private val onText: (String) -> Unit,
) {
    var available by mutableStateOf(false)
        private set
    var take by mutableStateOf<VoiceTake?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private var recognizer: SpeechRecognizer? = null

    fun refreshAvailability() {
        available = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
    }

    fun start(held: Boolean) {
        if (take != null) return
        if (!available) {
            error = Res.get(R.string.voice_unavailable)
            return
        }
        error = null
        take = VoiceTake(held)
        runCatching {
            val service = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = service
            service.setRecognitionListener(listener(service))
            service.startListening(intent())
        }.onFailure { fail(Res.get(R.string.voice_error_audio)) }
    }

    fun setCancelOnRelease(cancel: Boolean) {
        take?.takeIf { it.held }?.let { take = it.copy(cancelOnRelease = cancel) }
    }

    fun stop() {
        val active = take ?: return
        val released = active.release() ?: return cancel()
        take = released
        if (released.commit != null) {
            commit(released)
        } else if (!active.finishing) {
            runCatching { recognizer?.stopListening() }
                .onFailure { fail(Res.get(R.string.voice_error_audio)) }
        }
    }

    fun cancel() {
        take = null
        disposeRecognizer(abort = true)
    }

    private fun disposeRecognizer(abort: Boolean) {
        val service = recognizer ?: return
        recognizer = null
        if (abort) runCatching { service.cancel() }
        runCatching { service.destroy() }
    }

    fun fail(message: String) {
        cancel()
        error = message
    }

    fun consumeError() { error = null }

    private fun commit(result: VoiceTake) {
        val text = result.commit ?: return
        take = null
        if (text.isBlank()) error = Res.get(R.string.voice_empty) else onText(text)
    }

    private fun listener(service: SpeechRecognizer) = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onEndOfSpeech() {
            if (service === recognizer) take = take?.copy(finishing = true)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (service !== recognizer) return
            val text = partialResults.firstResult().orEmpty()
            if (text.isNotBlank()) take = take?.copy(partial = text)
        }

        override fun onResults(results: Bundle?) {
            if (service !== recognizer) return
            val result = take?.copy(finalText = results.firstResult().orEmpty()) ?: return
            disposeRecognizer(abort = false)
            take = result
            commit(result)
        }

        override fun onError(error: Int) {
            if (service === recognizer) fail(describe(error))
        }
    }

    /** 识别参数：中文优先，也允许说英文；只要一段短语音。 */
    private fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
        )
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        // 跟随界面语言：中文界面就按中文识别，不说人话的"中英混识"反而更差
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag())
    }

    private fun localeTag(): String = SpeechLang.sttTag()

    private fun describe(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> Res.get(R.string.voice_error_audio)
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> Res.get(R.string.voice_error_permission)
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            Res.get(R.string.voice_error_network)
        SpeechRecognizer.ERROR_NO_MATCH -> Res.get(R.string.voice_empty)
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> Res.get(R.string.voice_error_busy)
        SpeechRecognizer.ERROR_SERVER -> Res.get(R.string.voice_error_server)
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Res.get(R.string.voice_empty)
        else -> Res.get(R.string.voice_unavailable)
    }
}

/** `Bundle` 里第一条识别结果。系统给的是 `ArrayList<String>`，取第一个。 */
private fun Bundle?.firstResult(): String? =
    this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

/** 切换话题、进入编辑、离开前台或打开抽屉时都必须释放麦克风。 */
@Composable
internal fun rememberVoiceInput(
    owner: Any?,
    enabled: Boolean,
    onText: (String) -> Unit,
): VoiceInputController {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestText by rememberUpdatedState(onText)
    val controller = remember(context, owner) { VoiceInputController(context) { latestText(it) } }
    DisposableEffect(controller, lifecycle, enabled) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> controller.refreshAvailability()
                Lifecycle.Event.ON_PAUSE -> controller.cancel()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.cancel()
        }
    }
    // 个别厂商的服务在 stopListening 后没有回调，不能因此永久锁住发送键。
    val take = controller.take
    LaunchedEffect(controller, take?.finishing, take?.finalText != null) {
        if (take?.finishing == true && take.finalText == null) {
            delay(8_000L)
            if (controller.take?.finishing == true && controller.take?.finalText == null) {
                controller.fail(Res.get(R.string.voice_empty))
            }
        }
    }
    return controller
}
