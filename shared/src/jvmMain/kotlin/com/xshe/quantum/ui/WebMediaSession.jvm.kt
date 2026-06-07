package com.xshe.quantum.ui

import com.xshe.quantum.audio.AudioPlayer
import com.xshe.quantum.viewmodel.QuantumViewModel

// Desktop does not run in a browser, so the web Media Session API is not available.
actual fun setupWebMediaSession(player: AudioPlayer, viewModel: QuantumViewModel) {
    // no-op
}
