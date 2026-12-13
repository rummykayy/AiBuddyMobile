package com.buddy.mobile.connectivity.websocket

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object WebSocketDiModule {
    @Provides
    @Singleton
    fun provideBuddyWebSocketClient(): BuddyWebSocketClient = BuddyWebSocketClient()
}
