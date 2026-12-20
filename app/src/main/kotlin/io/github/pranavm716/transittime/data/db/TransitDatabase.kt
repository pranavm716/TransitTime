package io.github.pranavm716.transittime.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.pranavm716.transittime.data.model.Departure
import io.github.pranavm716.transittime.data.model.DelayColorMode
import io.github.pranavm716.transittime.data.model.DisplayMode
import io.github.pranavm716.transittime.data.model.WidgetConfig

class Converters {
    @TypeConverter
    fun fromList(value: List<String>): String = value.joinToString(",")

    @TypeConverter
    fun toList(value: String): List<String> =
        if (value.isEmpty()) emptyList() else value.split(",")

    @TypeConverter
    fun fromDisplayMode(value: DisplayMode): String = value.name

    @TypeConverter
    fun toDisplayMode(value: String): DisplayMode = DisplayMode.valueOf(value)

    @TypeConverter
    fun fromDelayColorMode(value: DelayColorMode): String = value.name

    @TypeConverter
    fun toDelayColorMode(value: String): DelayColorMode = DelayColorMode.valueOf(value)
}

@Database(entities = [Departure::class, WidgetConfig::class], version = 7, exportSchema = false)
@TypeConverters(Converters::class)
abstract class TransitDatabase : RoomDatabase() {
    abstract fun departureDao(): DepartureDao
    abstract fun widgetConfigDao(): WidgetConfigDao

    companion object {
        @Volatile
        private var instance: TransitDatabase? = null

        // Drops the hybrid display mode. The table is rebuilt because SQLite on older Android
        // versions doesn't support DROP COLUMN.
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `widget_configs_new` (
                        `widgetId` INTEGER NOT NULL,
                        `stopId` TEXT NOT NULL,
                        `stopName` TEXT NOT NULL,
                        `agency` TEXT NOT NULL,
                        `filteredHeadsigns` TEXT NOT NULL,
                        `maxDepartures` INTEGER NOT NULL,
                        `lastFetchedAt` INTEGER NOT NULL,
                        `lastErrorLabel` TEXT,
                        `displayMode` TEXT NOT NULL,
                        `delayColorMode` TEXT NOT NULL,
                        PRIMARY KEY(`widgetId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `widget_configs_new` (
                        widgetId, stopId, stopName, agency, filteredHeadsigns, maxDepartures,
                        lastFetchedAt, lastErrorLabel, displayMode, delayColorMode
                    )
                    SELECT
                        widgetId, stopId, stopName, agency, filteredHeadsigns, maxDepartures,
                        lastFetchedAt, lastErrorLabel,
                        CASE WHEN displayMode = 'HYBRID' THEN 'RELATIVE' ELSE displayMode END,
                        delayColorMode
                    FROM `widget_configs`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `widget_configs`")
                db.execSQL("ALTER TABLE `widget_configs_new` RENAME TO `widget_configs`")
            }
        }

        fun getInstance(context: Context): TransitDatabase {
            return instance ?: synchronized(this) {
                Room.databaseBuilder(
                                context.applicationContext,
                                TransitDatabase::class.java,
                                "transit_database"
                            ).addMigrations(MIGRATION_6_7).fallbackToDestructiveMigration(false).build().also { instance = it }
            }
        }
    }
}
