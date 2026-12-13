package com.buddy.mobile.ai.audio

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AudioDiModule {

    @Binds
    @Singleton
    abstract fun bindSpeechToTextEngine(impl: AndroidSpeechToTextEngine): SpeechToTextEngine

    @Binds
    @Singleton
    abstract fun bindTextToSpeechEngine(impl: AndroidTextToSpeechEngine): TextToSpeechEngine

    companion object {
        @Provides
        @Singleton
        fun provideVoiceActivityDetector(): VoiceActivityDetector = EnergyFrameVadDetector(
            speechRmsThreshold = 550.0,
            startTriggerFrames = 3,
            hangoverSilenceFrames = 12,
            adaptiveNoiseFloor = true
        )
    }
}
