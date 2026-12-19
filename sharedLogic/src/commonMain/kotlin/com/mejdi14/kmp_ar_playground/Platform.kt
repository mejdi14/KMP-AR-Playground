package com.mejdi14.kmp_ar_playground

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform
