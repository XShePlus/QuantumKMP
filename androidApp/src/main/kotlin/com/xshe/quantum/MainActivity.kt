package com.xshe.quantum

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.core.app.ActivityCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.xshe.quantum.filepicker.AndroidFilePicker
import com.xshe.quantum.service.MusicService

class MainActivity : ComponentActivity() {
    private var musicService: MusicService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as MusicService.MusicBinder
            musicService = binder.getService()
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            musicService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须先于 super.onCreate() 调用 SplashScreen API。
        // 启动时系统会显示 AndroidManifest 上配的 Theme.Quantum.Starting（icon + 背景色），
        // installSplashScreen() 内部注册一个 OnPreDrawListener：第一帧绘制前不解除 splash，
        // 第一帧后自动切到 postSplashScreenTheme=Theme.Quantum。
        // 不调的话 Android 12+ 系统会自行处理 splash 但不会保留 icon 动画。
        installSplashScreen()
        super.onCreate(savedInstanceState)
        ApplicationContextHolder.init(this)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                101
            )
        }

        Intent(this, MusicService::class.java).also { intent ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }

        setContent {
            AppWithFilePicker()
        }
    }

    override fun onStart() {
        super.onStart()
        MusicService.isActivityVisible = true
    }

    override fun onStop() {
        super.onStop()
        MusicService.isActivityVisible = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        musicService?.handleNotificationIntent(intent)
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }
}

@Composable
fun AppWithFilePicker() {
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            AndroidFilePicker.onFilesPicked(uris)
        }
    }

    LaunchedEffect(Unit) {
        AndroidFilePicker.setCallback { _ ->
            filePickerLauncher.launch(arrayOf("audio/*"))
        }
    }

    App()
}
