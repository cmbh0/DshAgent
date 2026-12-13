package com.simplechat.app.ui.common

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset

/**
 * 全局转场规格。
 *
 * **所有页面切换都从这里取** —— 时长、缓动、位移量只定义一次。
 * 不然「设置页滑 1/4 屏、搜索页滑 1/3 屏」这种不一致会一处长出来，
 * 而转场恰恰是那种每一处都差一点、整体就是不对劲的东西。
 */

/**
 * 转场时长 300ms。
 *
 * 对齐 Android 平台自己的 Activity 切换（Material 的 medium 档）。
 * 再短会"闪一下"，再长有拖沓感 —— 平台选这个数是有原因的。
 *
 * 抽屉展开成搜索页也用它，两处节奏才是一致的。
 */
const val MotionDurationMs = 300

/**
 * 折叠 / 展开的时长 220ms。
 *
 * 比转场快一档 —— 折叠的距离往往很大（一条几万像素的消息），拖久了会像在等它。
 * **用户气泡与思考面板共用这一个数**：两处都是"折叠"，节奏不一致会很明显。
 */
const val FoldAnimMs = 220

/** 缓动：平台标准的先快后慢。 */
val MotionEasing: Easing = FastOutSlowInEasing

/**
 * 页面共用一条接缝，前进向左推，返回向右推。
 * 两页用相同的时长和距离，不在输入法调整布局时混合两份半透明的图标与文字。
 */
fun AnimatedContentTransitionScope<*>.screenTransform(forward: Boolean): ContentTransform {
    val slide = tween<IntOffset>(MotionDurationMs, easing = MotionEasing)
    val sign = if (forward) 1 else -1
    val enter = slideInHorizontally(slide) { width -> sign * width }
    val exit = slideOutHorizontally(slide) { width -> -sign * width }
    return enter togetherWith exit
}
