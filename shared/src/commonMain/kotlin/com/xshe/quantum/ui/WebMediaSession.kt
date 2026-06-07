package com.xshe.quantum.ui

import com.xshe.quantum.audio.AudioPlayer
import com.xshe.quantum.viewmodel.QuantumViewModel

/**
 * Wire the platform Media Session (lock-screen / hardware media-key integration) to
 * the [QuantumViewModel] state. No-op on platforms that do not implement this.
 *
 * @param player The audio player driving playback.
 * @param viewModel The view model that owns the current track, playing state, and actions.
 */
expect fun setupWebMediaSession(player: AudioPlayer, viewModel: QuantumViewModel)
