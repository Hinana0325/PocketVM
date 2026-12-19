package dev.pocketvm.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * PocketVM 的 Room 数据库（P2 数据层），version 2。
 *
 * 只有虚拟机配置一张业务表（[VmConfigEntity]）+ 一张迁移标记表
 *（[MetaEntry]）。运行清单、诊断事件、AgentFeed 仍是文件（追加型日志，
 * 不是结构化配置，不进 Room——见 [dev.pocketvm.data.VmConfigRepository]）。
 *
 * 注意两点：
 * - `exportSchema = false`：没配 Room Gradle Plugin 的 schema 输出目录，
 *   不导出 schema JSON；将来要留 schema 历史时再开插件。
 * - 没有 `fallbackToDestructiveMigration`：改表结构必须写 `Migration`，
 *   绝不能靠清库——清库等于删掉用户全部虚拟机配置。
 * - v1→v2：vm_configs 加 enableTpm 列（虚拟 TPM 2.0 开关），已有行默认 0
 *  （关），升级不改变已有虚拟机行为。
 */
@Database(
    entities = [VmConfigEntity::class, MetaEntry::class],
    version = 2,
    exportSchema = false,
)
abstract class VmDatabase : RoomDatabase() {

    abstract fun vmConfigDao(): VmConfigDao

    companion object {
        /** v1→v2 迁移 SQL，单独成常量供单测核对列名/默认值与 Entity 一致。 */
        const val MIGRATION_1_2_SQL =
            "ALTER TABLE vm_configs ADD COLUMN enableTpm INTEGER NOT NULL DEFAULT 0"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(MIGRATION_1_2_SQL)
            }
        }

        fun create(context: Context): VmDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                VmDatabase::class.java,
                "pocketvm.db",
            ).addMigrations(MIGRATION_1_2).build()
    }
}
