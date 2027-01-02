package com.epod.reader.data

import androidx.room.Room
import com.epod.eink.testsqlite.JdbcSupportSQLiteOpenHelperFactory
import com.epod.eink.testsqlite.JdbcTestContext
import java.io.File
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import com.epod.reader.data.db.ReaderDatabase

abstract class ReaderDatabaseSqliteTestBase {
    @get:Rule
    val tempFolder = TemporaryFolder()

    protected lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = tempFolder.newFolder("reader_sqlite_test")
    }

    @After
    fun tearDown() {
        // Cleaned up by TemporaryFolder rule
    }

    protected fun openReaderDatabase(dbFile: File): Pair<ReaderDatabase, java.util.concurrent.ExecutorService> {
        val executor = Executors.newSingleThreadExecutor()
        val db = Room.databaseBuilder(
            JdbcTestContext("com.epod.reader.test"),
            ReaderDatabase::class.java,
            dbFile.absolutePath,
        )
            .openHelperFactory(JdbcSupportSQLiteOpenHelperFactory(dbFile))
            .setQueryExecutor(executor)
            .setTransactionExecutor(executor)
            .allowMainThreadQueries()
            .addMigrations(
                ReaderDatabase.MIGRATION_1_2,
                ReaderDatabase.MIGRATION_2_3,
                ReaderDatabase.MIGRATION_3_4,
                ReaderDatabase.MIGRATION_4_5,
                ReaderDatabase.MIGRATION_5_6,
                ReaderDatabase.MIGRATION_6_7,
                ReaderDatabase.MIGRATION_7_8,
                ReaderDatabase.MIGRATION_8_9,
                ReaderDatabase.MIGRATION_9_10,
                ReaderDatabase.MIGRATION_10_11,
                ReaderDatabase.MIGRATION_11_12,
                ReaderDatabase.MIGRATION_12_13,
                ReaderDatabase.MIGRATION_13_14,
            )
            .build()
        return db to executor
    }

}
