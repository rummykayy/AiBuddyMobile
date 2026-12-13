package com.buddy.mobile.core.network

import com.buddy.mobile.core.security.TokenVault
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkDiModule {

    @Provides
    @Singleton
    fun provideBuddyNetworkJson(): Json = BuddyNetworkJson.instance

    @Provides
    @Singleton
    fun provideBaseOkHttpClient(): OkHttpClient =
        OkHttpBuddyCloudClient.defaultOkHttpBuilder().build()

    @Provides
    @Singleton
    fun provideBuddyCloudApi(
        config: BuddyCloudConfig,
        tokenVault: TokenVault,
        json: Json,
        baseOkHttpClient: OkHttpClient
    ): BuddyCloudApi = OkHttpBuddyCloudClient(
        config = config,
        tokenVault = tokenVault,
        json = json,
        baseHttpClient = baseOkHttpClient
    )
}
