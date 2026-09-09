package com.xshe.quantum

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SystemFont
import com.xshe.quantum.ui.theme.LocalAppFontFamily
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.Font
import quantumkmp.webapp.generated.resources.NotoSansSC_Core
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
 * 这里先等待常用字核心字体，再进入 App。完整字体延迟到首屏完成后加载，以保留生僻字
 * 覆盖，同时避免 2.4 MB 原始字体阻塞启动。不要手动 getFontResourceBytes +
 * LoadedFont(data=...)：那会显著放大 production wasm。
 */
@OptIn(ExperimentalTextApi::class)
@Composable
internal fun WithFontResourcesLoaded(
    content: @Composable () -> Unit
) {
    val core = Font(Res.font.NotoSansSC_Core, FontWeight.Normal)
    if (core.isDefaultResourceFont()) return

    var loadFullFont by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(FULL_FONT_LOAD_DELAY_MS)
        loadFullFont = true
    }

    val full = if (loadFullFont) {
        Font(Res.font.NotoSansSC_Regular, FontWeight.Normal)
    } else {
        null
    }
    val active = full?.takeUnless { it.isDefaultResourceFont() } ?: core

    val loadedFontFamily = remember(active) {
        // Keep only the regular CJK font on the startup path. Bold text is synthesized by Skia
        // from the same typeface, which avoids another 2.4 MB font fetch before App starts.
        FontFamily(active)
    }
    CompositionLocalProvider(LocalAppFontFamily provides loadedFontFamily) {
        content()
    }
}

@OptIn(ExperimentalTextApi::class)
private fun Any.isDefaultResourceFont(): Boolean =
    this is SystemFont && identity == DEFAULT_RESOURCE_FONT_IDENTITY

private const val DEFAULT_RESOURCE_FONT_IDENTITY = "org.jetbrains.compose.resources.defaultFont"
private const val FULL_FONT_LOAD_DELAY_MS = 1_500L
