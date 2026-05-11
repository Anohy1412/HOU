package com.example.hou.data.network

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

object RetrofitClient {

    private const val TMAP_BASE_URL = "https://apis.openapi.sk.com/"

    private val okHttpClient = OkHttpClient.Builder()
        .addInterceptor(
            HttpLoggingInterceptor { message -> Log.d("TMapNavi", message) }
                .apply { level = HttpLoggingInterceptor.Level.BODY }
        )
        .build()

    val tmapService: TMapApiService by lazy {
        Retrofit.Builder()
            .baseUrl(TMAP_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(TMapApiService::class.java)
    }
}
