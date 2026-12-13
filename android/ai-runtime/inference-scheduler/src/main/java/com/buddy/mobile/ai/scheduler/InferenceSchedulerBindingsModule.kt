package com.buddy.mobile.ai.scheduler

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class InferenceSchedulerBindingsModule {

    @Binds
    @Singleton
    abstract fun bindInferenceScheduler(impl: LocalInferenceScheduler): InferenceScheduler
}
