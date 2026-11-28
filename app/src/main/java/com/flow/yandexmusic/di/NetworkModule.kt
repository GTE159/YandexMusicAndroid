package com.flow.yandexmusic.di

import android.content.Context
import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.data.network.TokenHolder
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.network.YandexApiHeadersInterceptor
import com.flow.yandexmusic.data.network.YandexMusicApi
import com.flow.yandexmusic.domain.model.YMJson
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideTokenHolder(secureVault: SecureVault): TokenHolder {
        return TokenHolder().apply {
            set(secureVault.getToken())
        }
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        @ApplicationContext context: Context,
        tokenHolder: TokenHolder
    ): OkHttpClient {
        val baseUrl = YMNetworkClient.DEFAULT_BASE_URL.toHttpUrl()
        val cacheDir = File(context.cacheDir, "ym_network_cache")
        val diskCache = Cache(cacheDir, 20L * 1024L * 1024L)

        return OkHttpClient.Builder()
            .cache(diskCache)
            .addInterceptor(YandexApiHeadersInterceptor(baseUrl.host, tokenHolder))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @Provides
    @Singleton
    fun provideRetrofit(
        okHttpClient: OkHttpClient,
        json: Json
    ): Retrofit {
        return Retrofit.Builder()
            .baseUrl("${YMNetworkClient.DEFAULT_BASE_URL}/")
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
    }

    @Provides
    @Singleton
    fun provideYandexMusicApi(retrofit: Retrofit): YandexMusicApi {
        return retrofit.create(YandexMusicApi::class.java)
    }
}
