package com.sadacam

enum class AudioMode(
    val labelAr: String,
    val defaultReverb: Float,
    val defaultDenoise: Float,
    val defaultDoubler: Float
) {
    QURAN("قرآن", 0.24f, 0.80f, 0.08f),
    NASHEED("إنشاد", 0.36f, 0.80f, 0.22f),
    PODCAST("بودكاست", 0.06f, 0.85f, 0.0f),
    RAW("عادي", 0.0f, 0.0f, 0.0f)
}

enum class CinemaLut(val labelAr: String, val id: Int) {
    WARM_FILM("سينما دافئة", 1),
    STUDIO_CLEAN("استوديو نقي", 2),
    MOODY_NIGHT("ليلي فخم", 3),
    NONE("طبيعي", 0)
}
