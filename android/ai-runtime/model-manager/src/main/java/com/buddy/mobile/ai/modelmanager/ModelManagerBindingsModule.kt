package com.buddy.mobile.ai.modelmanager

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ModelManagerBindingsModule {

    @Binds
    @Singleton
    abstract fun bindDeviceCapabilityProfiler(
        impl: AndroidDeviceCapabilityProfiler
    ): DeviceCapabilityProfiler

    @Binds
    @Singleton
    abstract fun bindDeviceTelemetrySampler(
        impl: AndroidDeviceTelemetrySampler
    ): DeviceTelemetrySampler
}
