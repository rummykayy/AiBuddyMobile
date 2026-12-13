package com.buddy.mobile.connectivity.ble

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class BleDiModule {
    @Binds
    @Singleton
    abstract fun bindBuddyBleClient(impl: AndroidBleGattClient): BuddyBleClient
}
