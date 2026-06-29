package com.xshe.quantum

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.xshe.quantum.settings.createSettings
import com.xshe.quantum.ui.FirstComposeView
import com.xshe.quantum.ui.MainComposeView
import com.xshe.quantum.ui.setupWebMediaSession
import com.xshe.quantum.ui.theme.QuantumTheme
import com.xshe.quantum.viewmodel.QuantumViewModel
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun App(modifier: Modifier = Modifier) {
    QuantumTheme {
        val settings = remember { createSettings("com.xshe.quantum") }
        val vm = viewModel {
            QuantumViewModel(settings)
        }
        val snackbarState = remember { SnackbarHostState() }

        LaunchedEffect(Unit) {
            vm.initialize()
            val player = vm.audioPlayer
            if (player != null) {
                setupWebMediaSession(player, vm)
            }
        }

        // 把当前房间同步到后端 MusicService：Service onCreate 会从 prefs 恢复，
        // 若 prefs 是上一次会话残留，就会 SSE 连到旧房间 / 灵动岛显示旧房间名。
        // 观察 roomName / savedHost / userName，任一变化即重新同步。
        LaunchedEffect(vm.roomName, vm.savedHost, vm.userName) {
            if (vm.roomName.isNotBlank() && vm.savedHost.isNotBlank() && vm.userName.isNotBlank()) {
                vm.audioPlayer?.syncRoom(vm.savedHost, vm.roomName, vm.userName)
            }
        }

        LaunchedEffect(vm) {
            launch {
                vm.toastMessages.collect { message ->
                    snackbarState.showSnackbar(
                        message = message,
                        duration = SnackbarDuration.Short
                    )
                }
            }
        }

        Scaffold(
            modifier = modifier
                .fillMaxSize()
                .background(color = MiuixTheme.colorScheme.background),
            snackbarHost = { SnackbarHost(state = snackbarState) }
        ) { innerPadding ->
            if (vm.isFirstLaunch) {
                FirstComposeView(
                    modifier = Modifier
                        .padding(innerPadding)
                        .background(color = MiuixTheme.colorScheme.background),
                    onConfirm = { name -> vm.saveUserName(name) }
                )
            } else {
                MainComposeView(
                    modifier = Modifier
                        .padding(innerPadding)
                        .background(color = MiuixTheme.colorScheme.background),
                    viewModel = vm
                )
            }
        }
    }
}
