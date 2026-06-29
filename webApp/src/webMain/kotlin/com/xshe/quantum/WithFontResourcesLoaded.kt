package com.xshe.quantum

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SystemFont
import com.xshe.quantum.ui.theme.LocalAppFontFamily
import org.jetbrains.compose.resources.Font
import quantumkmp.webapp.generated.resources.NotoSansSC_Regular
import quantumkmp.webapp.generated.resources.Res

/**
 * Web 端中文字体注入。
 *
 * composeResources/font/ 下必须放 raw sfnt TTF/OTF；Compose Web 在 canvas 内由
 * Skia FontMgr.makeFromData 渲染，不能使用浏览器 CSS font fallback，也不能依赖 woff2。
 *
 * org.jetbrains.compose.resources.Font() 在 Web 上会先返回 Skiko 内置默认字体
 * (identity=org.jetbrains.compose.resources.defaultFont)，再异步替换为真实字体；
 * 内置默认字体没有 CJK 覆盖，会把中文首帧布局成 tofu 方块。MiuixTheme 内部又会
 * remember 首次传入的 TextStyles，因此后续字体替换不一定能刷新整棵 UI。
 *
 * 这里等待 Font(resource) 返回真实外部字体后才进入 App。不要手动 getFontResourceBytes +
 * LoadedFont(data=...)：那会让 production wasm 从 ~3.9MB 膨胀到 development 级别的
 * ~26MB。
 */
@OptIn(ExperimentalTextApi::class)
@Composable
internal fun WithFontResourcesLoaded(
    content: @Composable () -> Unit
) {
    val regular = Font(Res.font.NotoSansSC_Regular, FontWeight.Normal)
    if (regular is SystemFont && regular.identity == DEFAULT_RESOURCE_FONT_IDENTITY) return

    val loadedFontFamily = remember(regular) {
        // Keep only the regular CJK font on the startup path. Bold text is synthesized by Skia
        // from the same typeface, which avoids another 2.4 MB font fetch before App starts.
        FontFamily(regular)
    }
    CompositionLocalProvider(LocalAppFontFamily provides loadedFontFamily) {
        content()
    }
}

private const val DEFAULT_RESOURCE_FONT_IDENTITY = "org.jetbrains.compose.resources.defaultFont"
