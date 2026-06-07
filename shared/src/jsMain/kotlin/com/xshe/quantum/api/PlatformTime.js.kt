package com.xshe.quantum.api

import kotlin.js.Date

actual fun currentTimeMillis(): Long = Date.now().toLong()
