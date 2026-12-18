package com.vivid.feature.streaming.di

import com.vivid.core.remote.StreamControl
import com.vivid.feature.streaming.CameraFactory
import com.vivid.feature.streaming.MediaMetadataReplayThumbnailStore
import com.vivid.feature.streaming.RtmpCamera2Factory
import com.vivid.feature.streaming.ReplayLibrary
import com.vivid.feature.streaming.ReplayStorage
import com.vivid.feature.streaming.ReplayThumbnailStore
import com.vivid.feature.streaming.replayStorage
import com.vivid.feature.streaming.StreamingEngineStreamControl
import com.vivid.feature.streaming.source.DisplayFactory
import com.vivid.feature.streaming.source.PlayerFactory
import com.vivid.feature.streaming.source.RtmpDisplay2Factory
import com.vivid.feature.streaming.source.RtmpPlayerFactory
import com.vivid.feature.streaming.source.UvcVideoSource
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class StreamingFeatureBindingModule {

    @Binds
    @Singleton
    abstract fun bindCameraFactory(
        factoryImpl: RtmpCamera2Factory,
    ): CameraFactory

    @Binds
    @Singleton
    abstract fun bindDisplayFactory(
        factoryImpl: RtmpDisplay2Factory,
    ): DisplayFactory

    @Binds
    @Singleton
    abstract fun bindPlayerFactory(
        factoryImpl: RtmpPlayerFactory,
    ): PlayerFactory

    @Binds
    @Singleton
    abstract fun bindUvcFactory(
        factoryImpl: UvcVideoSource,
    ): UvcVideoSource

    @Binds
    @Singleton
    abstract fun bindStreamControl(
        impl: StreamingEngineStreamControl,
    ): StreamControl

    @Binds
    @Singleton
    abstract fun bindReplayThumbnailStore(
        impl: MediaMetadataReplayThumbnailStore,
    ): ReplayThumbnailStore

    @Binds
    @Singleton
    abstract fun bindYouTubeAuthClient(
        impl: com.vivid.feature.streaming.youtube.GoogleAuthorizationYouTubeAuthClient,
    ): com.vivid.feature.streaming.youtube.YouTubeAuthClient

    @Binds
    @Singleton
    abstract fun bindYouTubeTokenStore(
        impl: com.vivid.feature.streaming.youtube.DataStoreYouTubeTokenStore,
    ): com.vivid.feature.streaming.youtube.YouTubeTokenStore

    @Binds
    @Singleton
    abstract fun bindYouTubeLiveApi(
        impl: com.vivid.feature.streaming.youtube.KtorYouTubeLiveApi,
    ): com.vivid.feature.streaming.youtube.YouTubeLiveApi
}

@Module
@InstallIn(SingletonComponent::class)
object StreamingFeatureScopeModule {

    @Provides
    @Singleton
    fun provideStreamControlScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides
    @Singleton
    fun provideReplayLibrary(
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
        thumbnails: ReplayThumbnailStore,
    ): ReplayLibrary = ReplayLibrary(replayStorage(context), thumbnails)
}
