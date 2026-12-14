package com.resquex.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [EmergencyEntity::class, EmergencyEventEntity::class],
    version = 2,
    exportSchema = false
)
abstract class EmergencyDatabase : RoomDatabase() {

    abstract fun emergencyDao(): EmergencyDao
    abstract fun emergencyEventDao(): EmergencyEventDao

    companion object {
        @Volatile
        private var INSTANCE: EmergencyDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `emergency_events` (
                        `eventId` TEXT NOT NULL,
                        `timestampMs` INTEGER NOT NULL,
                        `suspectedType` TEXT NOT NULL,
                        `severity` TEXT NOT NULL,
                        `peakAccelerationMs2` REAL NOT NULL,
                        `peakGForce` REAL NOT NULL,
                        `confidence` REAL NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `latitude` REAL,
                        `longitude` REAL,
                        `locationAccuracyMeters` REAL,
                        `locationTimestampMs` INTEGER,
                        `connectivityStatus` TEXT NOT NULL,
                        `confirmationStatus` TEXT NOT NULL,
                        `sosActivationStatus` TEXT NOT NULL,
                        `communicationChannel` TEXT NOT NULL,
                        `syncStatus` TEXT NOT NULL,
                        `retryCount` INTEGER NOT NULL,
                        `notes` TEXT NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`eventId`)
                    )
                    """.trimIndent()
                )
            }
        }

        fun getDatabase(context: Context): EmergencyDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    EmergencyDatabase::class.java,
                    "resque_x_database"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()

                INSTANCE = instance
                instance
            }
        }
    }
}