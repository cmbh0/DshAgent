package com.simplechat.app.ui.chat

/** 预览与草稿分开。某些识别器在用户松手之前就已回传终稿，此时仍能上滑取消。 */
internal data class VoiceTake(
    val held: Boolean,
    val partial: String = "",
    val finalText: String? = null,
    val finishing: Boolean = false,
    val cancelOnRelease: Boolean = false,
) {
    val commit: String? get() = finalText?.takeUnless { held || cancelOnRelease }

    fun release(): VoiceTake? =
        if (cancelOnRelease) null else copy(held = false, finishing = true)
}

/** 仅插入，不替换选区。英文单词之间留空格，中日韩文字和已有空白保持原样。 */
internal fun insertDictation(text: String, caret: Int, dictated: String): Pair<String, Int> {
    val position = caret.coerceIn(0, text.length)
    val spoken = dictated.trim()
    if (spoken.isEmpty()) return text to position
    fun word(c: Char?): Boolean = c != null && c.code < 128 && c.isLetterOrDigit()
    val before = if (word(text.getOrNull(position - 1)) && word(spoken.first())) " " else ""
    val after = if (word(spoken.last()) && word(text.getOrNull(position))) " " else ""
    val inserted = before + spoken + after
    return text.substring(0, position) + inserted + text.substring(position) to position + inserted.length
}
