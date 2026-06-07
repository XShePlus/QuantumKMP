package com.xshe.quantum.ui

import org.jetbrains.compose.resources.DrawableResource
import quantumkmp.shared.generated.resources.Res
import quantumkmp.shared.generated.resources.quantum

/**
 * 公共对外暴露的资源访问器。
 * 解决 Res 及其子属性在 shared 模块内是 internal，跨模块（如 desktopApp）无法引用的问题。
 */
object AppResources {
    /** Quantum app logo (1024x1024 JPG)。用于窗口图标 / 加载占位 / 顶部 Logo。 */
    val QuantumIcon: DrawableResource = Res.drawable.quantum
}
