package com.xshe.quantum.ui

import com.xshe.quantum.audio.AudioPlayer
import com.xshe.quantum.viewmodel.QuantumViewModel

// Android wires the system MediaSession via the platform MediaSessionCompat at the
// Activity/Service level; the web app has no equivalent, so this is a no-op.
actual fun setupWebMediaSession(player: AudioPlayer, viewModel: QuantumViewModel) {
    // no-op
}
