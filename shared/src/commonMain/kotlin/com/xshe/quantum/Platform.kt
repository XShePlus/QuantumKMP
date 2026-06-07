package com.xshe.quantum

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform