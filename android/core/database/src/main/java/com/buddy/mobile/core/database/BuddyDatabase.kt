package com.buddy.mobile.core.database

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        AccountEntity::class,
        RobotEntity::class,
        ConversationEntity::class,
        MessageEntity::class,
        MemoryEntity::class,
        MemorySyncQueueEntity::class,
        InstalledModelEntity::class,
        DeviceBenchmarkEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class BuddyDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun robotDao(): RobotDao
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun memoryDao(): MemoryDao
    abstract fun memorySyncQueueDao(): MemorySyncQueueDao
    abstract fun installedModelDao(): InstalledModelDao
    abstract fun deviceBenchmarkDao(): DeviceBenchmarkDao

    companion object {
        const val DATABASE_NAME: String = "buddy_mobile_ai.db"
    }
}
