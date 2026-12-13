package com.buddy.mobile.ai.conversation

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ConversationDiModule {

    @Binds
    @Singleton
    abstract fun bindComplexityClassifier(
        impl: DefaultQueryComplexityClassifier
    ): QueryComplexityClassifier
}
