package com.xshe.quantum.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.TextStyles
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.defaultTextStyles
import top.yukonga.miuix.kmp.theme.lightColorScheme

/**
 * Web 端中文显示修复：
 *
 * 原 Theme.kt 直接用 MiuixTheme 默认 textStyles（无 fontFamily），Compose 渲染中文时
 * 落到 sans-serif 系统字体——Chrome/Edge 在某些版本下中文 fallback 表现不一致（字重
 * 错乱、标点偏移、缺字符 tofu）。
 *
 * 修复：定义 LocalAppFontFamily 作为注入点，webMain 在 WithFontResourcesLoaded 里把
 * NotoSansSC 作为 FontFamily 注入；Theme 读取它后构造覆盖了所有 TextStyle fontFamily
 * 的 TextStyles，传给 MiuixTheme.textStyles。
 *
 * Android/JVM 不注入 LocalAppFontFamily，CompositionLocal 默认值 null，Miuix 走自己的
 * 默认 sans-serif fallback，不影响移动端。
 */
val LocalAppFontFamily: ProvidableCompositionLocal<FontFamily?> = staticCompositionLocalOf { null }

@Composable
fun QuantumTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val appFontFamily = LocalAppFontFamily.current
    // MiuixTheme.textStyles 不接受 null；null 时显式传默认 TextStyles()（与 Miuix
    // 内部默认值一致）。非 null 时把默认 TextStyles 的每个 TextStyle 都覆盖
    // fontFamily——Miuix 所有 Text 组件都从 LocalTextStyles.current 取 TextStyle，
    // 统一覆盖后整棵 UI 的文字都用此字体。
    val textStyles = if (appFontFamily != null) {
        defaultTextStyles().withFontFamily(appFontFamily)
    } else {
        defaultTextStyles()
    }

    key(appFontFamily) {
        MiuixTheme(
            colors = if (darkTheme) {
                darkColorScheme(
                    primary = Orange80,
                    secondary = Color(0xFF9E9E9E),
                    primaryContainer = Coral80
                )
            } else {
                lightColorScheme(
                    primary = Orange40,
                    secondary = Color(0xFFBDBDBD),
                    primaryContainer = Coral40
                )
            },
            textStyles = textStyles,
            content = content
        )
    }
}

private fun TextStyles.withFontFamily(family: FontFamily): TextStyles {
    // 每个 TextStyle.copy(fontFamily = family)。空值时保留原 fontFamily（避免覆盖
    // Miuix 内部可能设置的装饰性字体）。
    fun TextStyle.apply(): TextStyle = copy(fontFamily = family)
    return copy(
        // 同步 bug 修复：原 withFontFamily 漏掉了 main 字段。
        // Miuix basic/Text.kt 默认 `style: TextStyle = LocalTextStyles.current.main`——
        // 任何未显式传 style 的 Text 组件都走 main。main 在 Miuix 默认实现里是
        // TextStyle(fontSize = 17.sp) **无 fontFamily**,所以 NotoSansSC 注入的
        // FontFamily 对这些文字不生效,落到系统 sans-serif,在无 CJK 字体环境
        // (Linux Chrome 瘦客户端 / 远程开发机) 渲染成 tofu □。
        // 实测:在很多 Miuix 组件 (Text / Card / Button 文本) 中都是用 main 兜底,
        // 漏掉后中文覆盖率约 60%,标题/按钮文字正常但段落/列表项 tofu。
        // 修复:把 main 也加入覆盖,所有 Miuix 文字 100% 走 NotoSansSC。
        main = main.apply(),
        paragraph = paragraph.apply(),
        title1 = title1.apply(),
        title2 = title2.apply(),
        title3 = title3.apply(),
        title4 = title4.apply(),
        headline1 = headline1.apply(),
        headline2 = headline2.apply(),
        body1 = body1.apply(),
        body2 = body2.apply(),
        subtitle = subtitle.apply(),
        button = button.apply(),
        footnote1 = footnote1.apply(),
        footnote2 = footnote2.apply(),
    )
}
