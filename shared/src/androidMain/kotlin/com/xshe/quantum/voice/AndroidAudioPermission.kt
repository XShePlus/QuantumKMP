package com.xshe.quantum.voice

/**
 * 单例：持有 Activity 注册的 RECORD_AUDIO 权限请求 launcher。
 * 与 AndroidFilePicker 同样的模式：AppWithFilePicker 通过 setLauncher() 注入，
 * ViewModel 通过 requestAudioPermission() 触发，结果回调到 onPermissionResult()。
 */
object AndroidAudioPermission {
    private var launcher: (() -> Unit)? = null
    // 用列表而非单个字段：快速连续调用 request() 时，每个回调都排队，
    // 不会因后者覆盖前者导致第一个请求的结果永远丢失。
    // OS 权限对话框已经在显示时再次调用 launcher() 是安全的（系统幂等处理）。
    private val pendingCallbacks = mutableListOf<(Boolean) -> Unit>()

    /**
     * 由 AppWithFilePicker Composable 注入 ActivityResultLauncher 包装。
     * 传 null 时清除引用（Activity 销毁时由 DisposableEffect.onDispose 调用），
     * 避免持有已注销 Launcher 的 lambda 在 Activity 重建间隙被调用而抛异常。
     */
    fun setLauncher(launch: (() -> Unit)?) {
        launcher = launch
    }

    /** 请求 RECORD_AUDIO 权限，结果通过 [onResult] 回调。 */
    fun request(onResult: (Boolean) -> Unit) {
        val l = launcher
        if (l == null) {
            // launcher 尚未注册（理论上不会发生），降级为拒绝
            onResult(false)
            return
        }
        pendingCallbacks.add(onResult)
        // 仅在没有其他请求挂起时才启动对话框，避免重复弹出
        if (pendingCallbacks.size == 1) l()
    }

    /** 由 ActivityResult 回调调用。 */
    fun onPermissionResult(granted: Boolean) {
        val callbacks = pendingCallbacks.toList()
        pendingCallbacks.clear()
        callbacks.forEach { it(granted) }
    }
}

actual fun requestAudioPermission(onResult: (Boolean) -> Unit) {
    AndroidAudioPermission.request(onResult)
}
