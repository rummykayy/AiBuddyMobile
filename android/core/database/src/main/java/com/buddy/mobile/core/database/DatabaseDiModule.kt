package com.buddy.mobile.core.database

import android.content.Context
import androidx.room.Room
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseProvidesModule {

    @Provides
    @Singleton
    fun provideBuddyDatabase(@ApplicationContext context: Context): BuddyDatabase =
        Room.databaseBuilder(
            context,
            BuddyDatabase::class.java,
            BuddyDatabase.DATABASE_NAME
        )
            .fallbackToDestructiveMigration()
            .build()

    @Provides
    fun provideAccountDao(db: BuddyDatabase): AccountDao = db.accountDao()

    @Provides
    fun provideRobotDao(db: BuddyDatabase): RobotDao = db.robotDao()

    @Provides
    fun provideConversationDao(db: BuddyDatabase): ConversationDao = db.conversationDao()

    @Provides
    fun provideMessageDao(db: BuddyDatabase): MessageDao = db.messageDao()

    @Provides
    fun provideMemoryDao(db: BuddyDatabase): MemoryDao = db.memoryDao()

    @Provides
    fun provideMemorySyncQueueDao(db: BuddyDatabase): MemorySyncQueueDao = db.memorySyncQueueDao()

    @Provides
    fun provideInstalledModelDao(db: BuddyDatabase): InstalledModelDao = db.installedModelDao()

    @Provides
    fun provideDeviceBenchmarkDao(db: BuddyDatabase): DeviceBenchmarkDao = db.deviceBenchmarkDao()

    @Provides
    @Singleton
    fun provideDatabaseClock(): DatabaseClock = DatabaseClock { System.currentTimeMillis() }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DatabaseBindsModule {

    @Binds
    @Singleton
    abstract fun bindMemoryRepository(impl: LocalFirstMemoryRepository): MemoryRepository
}
