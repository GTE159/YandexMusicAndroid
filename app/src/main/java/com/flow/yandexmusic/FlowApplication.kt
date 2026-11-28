package com.flow.yandexmusic

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.SingletonImageLoader
import com.flow.yandexmusic.data.auth.SessionCoordinator
import com.flow.yandexmusic.ui.components.FlowImagePipeline
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class FlowApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var imagePipeline: FlowImagePipeline

    @Inject
    lateinit var sessionCoordinator: SessionCoordinator

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        sessionCoordinator.start()
        SingletonImageLoader.setSafe {
            imagePipeline.imageLoader.value
        }
    }
}
