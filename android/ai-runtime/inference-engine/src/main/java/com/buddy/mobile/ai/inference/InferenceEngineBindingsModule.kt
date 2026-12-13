package com.buddy.mobile.ai.inference

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class InferenceEngineBindingsModule {

    @Binds
    @Singleton
    abstract fun bindLlamaInferenceBackend(impl: BuddyLlamaRuntimeBackend): LlamaInferenceBackend

    @Binds
    @Singleton
    abstract fun bindLocalInferenceEngine(impl: LlamaLocalInferenceEngine): LocalInferenceEngine
}
