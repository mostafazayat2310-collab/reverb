package com.sadacam

enum class AudioMode(val labelAr: String, val defaultReverb: Float) {
    QURAN("قرآن", 0.22f),
    NASHEED("إنشاد", 0.34f),
    RAW("عادي", 0.0f)
}
