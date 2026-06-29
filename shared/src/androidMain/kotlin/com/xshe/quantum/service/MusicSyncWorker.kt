package com.xshe.quantum.service

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.xshe.quantum.api.QuantumApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * MusicSyncWorker — WorkManager 兜底同步任务（15 分钟周期）
 *
 * 定位：SSE 失联（如 Doze 模式）期间的辅助同步通道，不是主同步路径。
 *
 * 流程：
 *  1. 读 SharedPreferences("music_service") 取 host / room / user
 *  2. Service 未运行 → 直接 success（依赖 START_STICKY 自动重建）
 *  3. 调 QuantumApi.getMusicStatus 拉服务端状态 → service.applyMusicStatus 对齐
 *  4. service.reportLocalStatus 上报本地
 *  5. service.startSSE 兜底重连
 */
class MusicSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        const val WORK_NAME = "music_sync_work"
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val prefs = applicationContext.getSharedPreferences("music_service", Context.MODE_PRIVATE)
            val host = prefs.getString("host", "") ?: ""
            val room = prefs.getString("room", "") ?: ""
            val user = prefs.getString("user", "") ?: ""

            if (host.isBlank() || room.isBlank() || room == "null") {
                return@withContext Result.success()
            }

            val service = MusicService.getInstance()
            if (service == null) {
                Log.d("MusicSyncWorker", "MusicService not running, skip sync")
                return@withContext Result.success()
            }

            QuantumApi.getMusicStatus(host, room, user).onSuccess { status ->
                withContext(Dispatchers.Main) {
                    service.applyMusicStatus(status)
                }
            }

            withContext(Dispatchers.Main) {
                service.reportLocalStatus()
                service.startSSE()
            }

            Log.d("MusicSyncWorker", "Fallback sync completed")
            Result.success()
        } catch (e: Exception) {
            Log.e("MusicSyncWorker", "Sync failed", e)
            Result.retry()
        }
    }
}
