package com.simplechat.app.ui.chat

import com.simplechat.app.data.HistoryRetention
import com.simplechat.app.db.CompactionEntity

/**
 * The same check must guard both dropping history and injecting a recap. Old versions could
 * put an anchor on the unanswered user prompt. Replaying that recap loses its later answer,
 * so in that case prefer the intact local history until the next successful summary.
 */
internal fun CompactionEntity.onPath(path: List<UiMessage>): Boolean =
    summary.isNotBlank() && path.any {
        it.id == throughMessageId && it.role == MessageRole.ASSISTANT && !it.streaming
    }

internal fun List<CompactionEntity>.latestOnPath(path: List<UiMessage>): CompactionEntity? =
    filter { it.onPath(path) }.maxByOrNull { it.updatedAt }

/** Resolve the anchor in the original list, BEFORE filtering empty or streaming rows. */
internal fun orderedOutgoingMessages(
    path: List<UiMessage>,
    compaction: CompactionEntity?,
): List<UiMessage> {
    val cut = compaction?.takeIf { it.onPath(path) }
        ?.let { active -> path.indexOfFirst { it.id == active.throughMessageId } } ?: -1
    return path.asSequence()
        .drop(cut + 1)
        .filter { !it.streaming }
        .filter {
            it.content.isNotBlank() || it.attachments.isNotEmpty() ||
                (it.role == MessageRole.ASSISTANT && it.toolCalls.isNotEmpty())
        }
        .dropWhile { it.role != MessageRole.USER }
        .toList()
}

/**
 * Only trim history sent to the model. Text and arbitrary workspace files are never dropped.
 * A trailing user message is the current question, not part of the retention allowance.
 */
internal fun List<UiMessage>.retainMedia(
    limits: HistoryRetention,
    english: Boolean,
): List<UiMessage> {
    val current = lastIndex.takeIf { lastOrNull()?.role == MessageRole.USER }
    var historical = count { it.role == MessageRole.USER } - if (current != null) 1 else 0
    return mapIndexed { index, message ->
        if (index == current) return@mapIndexed message
        if (message.role == MessageRole.USER) historical--
        if (message.attachments.isEmpty()) return@mapIndexed message
        val kept = message.attachments.filter { attachment ->
            when {
                attachment.isImage -> historical < limits.imageTurns
                attachment.isFile && (attachment.mime.startsWith("audio/", ignoreCase = true) ||
                    attachment.mime.startsWith("video/", ignoreCase = true)) -> historical < limits.mediaTurns
                else -> true
            }
        }
        if (kept.size == message.attachments.size) return@mapIndexed message
        val content = when {
            message.content.isNotBlank() || kept.isNotEmpty() -> message.content
            message.attachments.any { it.isImage } -> if (english) "[Image omitted]" else "[已省略图片]"
            else -> if (english) "[Media omitted]" else "[已省略音视频]"
        }
        message.copy(attachments = kept, content = content)
    }
}
