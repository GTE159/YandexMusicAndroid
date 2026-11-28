package com.flow.yandexmusic.di

import android.content.Context
import androidx.room.Room
import com.flow.yandexmusic.data.local.FlowDatabase
import com.flow.yandexmusic.data.local.LikedTrackDao
import com.flow.yandexmusic.data.local.OfflineTrackDao
import com.flow.yandexmusic.data.local.SavedWavePresetDao
import com.flow.yandexmusic.domain.model.YMJson
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object StorageModule {

    @Provides
    @Singleton
    fun provideJson(): Json = YMJson

    @Provides
    @Singleton
    fun provideFlowDatabase(
        @ApplicationContext context: Context
    ): FlowDatabase {
        return Room.databaseBuilder(
            context,
            FlowDatabase::class.java,
            "flow_music.db"
        )
            .fallbackToDestructiveMigration(dropAllTables = true)
            .build()
    }

    @Provides
    fun provideOfflineTrackDao(database: FlowDatabase): OfflineTrackDao =
        database.offlineTrackDao()

    @Provides
    fun provideSavedWavePresetDao(database: FlowDatabase): SavedWavePresetDao =
        database.savedWavePresetDao()

    @Provides
    fun provideLikedTrackDao(database: FlowDatabase): LikedTrackDao =
        database.likedTrackDao()
}
