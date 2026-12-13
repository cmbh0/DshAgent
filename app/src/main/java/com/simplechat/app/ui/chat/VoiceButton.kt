package com.simplechat.app.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.simplechat.app.R
import com.simplechat.app.data.Res
import com.simplechat.app.ui.common.AppIcons
import com.simplechat.app.ui.common.IconCircleButton
import com.simplechat.app.ui.theme.LocalChatColors
import kotlinx.coroutines.delay

private const val HoldMs = 240L

/** 只在麦克风上接管手势。输入框的光标、中文选词、长按粘贴都留给系统。 */
@Composable
internal fun VoiceButton(
    voice: VoiceInputController,
    enabled: Boolean,
    onStart: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val colors = LocalChatColors.current
    val beforeStart by rememberUpdatedState(onStart)
    val allowed by rememberUpdatedState(enabled)
    // 仅原来的点击可以在授权后继续。重建或被中断的按压要重新确认。
    var permissionForHold by remember(voice) { mutableStateOf(true) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when {
            !allowed -> voice.cancel()
            !granted -> voice.fail(Res.get(R.string.voice_permission_denied))
            // 权限弹窗已经中断了原来的按压，不能悄悄开始一次没有松手事件的录音。
            permissionForHold -> voice.fail(Res.get(R.string.voice_permission_ready))
            else -> {
                beforeStart()
                voice.start(held = false)
            }
        }
    }
    fun begin(held: Boolean) {
        if (!allowed) return
        if (!voice.available) voice.refreshAvailability()
        if (!voice.available) {
            voice.fail(Res.get(R.string.voice_unavailable))
            return
        }
        val mic = Manifest.permission.RECORD_AUDIO
        if (ContextCompat.checkSelfPermission(context, mic) == PackageManager.PERMISSION_GRANTED) {
            beforeStart()
            voice.start(held)
        } else {
            permissionForHold = held
            permission.launch(mic)
        }
    }
    fun tap() {
        if (voice.take != null) voice.stop() else begin(held = false)
    }

    val take = voice.take
    val active = take != null
    val tint by animateColorAsState(
        when {
            take?.cancelOnRelease == true -> colors.danger
            active -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurface
        },
        label = "voiceTint",
    )
    val scale by animateFloatAsState(
        if (active) 1.10f else 1f,
        spring(dampingRatio = 0.62f, stiffness = 570f),
        label = "voicePress",
    )
    val description = stringResource(if (active) R.string.voice_stop else R.string.voice_tap_hint)
    Box(
        modifier = Modifier
            .size(32.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.45f
            }
            .background(if (active) tint.copy(alpha = 0.14f) else Color.Transparent, CircleShape)
            .border(1.dp, if (active) tint else colors.outline, CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = description
                if (enabled) onClick { tap(); true } else disabled()
            }
            .pointerInput(voice, enabled) {
                if (!enabled) return@pointerInput
                val cancelDistance = 52.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    // 已在点按录音时，第二次触摸只负责结束，不能重新开始。
                    if (voice.take != null) {
                        waitForUpOrCancellation()?.let { it.consume(); voice.stop() }
                        return@awaitEachGesture
                    }
                    val tapped = withTimeoutOrNull(HoldMs) {
                        val up = waitForUpOrCancellation()
                        up?.consume()
                        up != null
                    }
                    if (tapped != null) {
                        if (tapped) tap()
                        return@awaitEachGesture
                    }
                    begin(held = true)
                    if (voice.take?.held != true) return@awaitEachGesture
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed) break
                            val discard = down.position.y - change.position.y >= cancelDistance
                            if (discard != voice.take?.cancelOnRelease) {
                                voice.setCancelOnRelease(discard)
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            change.consume()
                            if (!change.pressed) {
                                voice.stop()
                                break
                            }
                        }
                    } finally {
                        if (voice.take?.held == true) voice.cancel()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (active) AppIcons.Stop else AppIcons.Mic,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(if (active) 14.dp else 18.dp),
        )
    }
}

@Composable
internal fun VoicePreview(take: VoiceTake, onCancel: () -> Unit) {
    BackHandler(onBack = onCancel)
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(take.finishing, take.finalText != null) {
        if (!take.finishing && take.finalText == null) {
            while (true) {
                delay(1_000)
                seconds++
            }
        }
    }
    val hint = when {
        take.cancelOnRelease -> R.string.voice_cancel_hint
        take.finalText != null -> R.string.voice_result_ready
        take.finishing -> R.string.voice_finishing
        take.held -> R.string.voice_hold_hint
        else -> R.string.voice_tap_stop
    }
    val colors = LocalChatColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(hint) + " · " + (seconds / 60) + ":" + (seconds % 60).toString().padStart(2, '0'),
                style = MaterialTheme.typography.labelMedium,
                color = if (take.cancelOnRelease) colors.danger else MaterialTheme.colorScheme.primary,
            )
            val transcript = take.finalText ?: take.partial
            if (transcript.isNotBlank()) {
                Text(
                    text = transcript,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.processText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconCircleButton(
            icon = AppIcons.Close,
            contentDescription = stringResource(R.string.voice_discard),
            tint = colors.processText,
            size = 32.dp,
            iconSize = 16.dp,
            onClick = onCancel,
        )
    }
}
