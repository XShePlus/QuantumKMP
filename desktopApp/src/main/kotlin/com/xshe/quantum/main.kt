package com.xshe.quantum

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import com.xshe.quantum.ui.AppResources
import org.jetbrains.compose.resources.painterResource

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "QuantumKMP",
        icon = painterResource(AppResources.QuantumIcon),
        state = WindowState(
            size = DpSize(1200.dp, 800.dp)
        )
    ) {
        App()
    }
}
