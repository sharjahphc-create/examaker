package com.example.core.model

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

object JsonSerialization {
    val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    inline fun <reified T> toJson(value: T): String =
        moshi.adapter(T::class.java).toJson(value)

    inline fun <reified T> fromJson(json: String): T? =
        runCatching { moshi.adapter(T::class.java).fromJson(json) }.getOrNull()
}
