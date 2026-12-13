package com.simplechat.app.ui.common

/** 语音仅由麦克风按钮触发；普通点按和长按都不会自动发送结果。 */
const val VoiceInputEnabled = true

/**
 * 朗读（系统 TTS）。
 *
 * 与 [VoiceInputEnabled] 相互独立：朗读只要系统里有 TTS 引擎就能用，
 * 不需要麦克风权限，所以它单独开着。
 */
const val ReadAloudEnabled = true
