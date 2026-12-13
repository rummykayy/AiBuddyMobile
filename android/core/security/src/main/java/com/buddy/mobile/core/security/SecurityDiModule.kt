package com.buddy.mobile.core.security

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SecurityDiModule {

    @Binds
    @Singleton
    abstract fun bindEncryptedKeyValueStore(
        impl: AndroidEncryptedKeyValueStore
    ): EncryptedKeyValueStore

    @Binds
    @Singleton
    abstract fun bindTokenVault(
        impl: SecureTokenVault
    ): TokenVault
}
