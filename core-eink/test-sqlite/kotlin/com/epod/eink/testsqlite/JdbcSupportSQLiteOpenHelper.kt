package com.epod.eink.testsqlite

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.CharArrayBuffer
import android.database.ContentObserver
import android.database.Cursor
import android.database.DataSetObserver
import android.database.sqlite.SQLiteTransactionListener
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class JdbcTestContext(private val testPackageName: String) : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this
    override fun getPackageName(): String = testPackageName
}

class JdbcSupportSQLiteOpenHelperFactory(
    private val dbFile: File,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        return JdbcSupportSQLiteOpenHelper(
            dbFile = dbFile,
            databaseName = configuration.name,
            callback = configuration.callback,
        )
    }
}

private class JdbcSupportSQLiteOpenHelper(
    private val dbFile: File,
    override val databaseName: String?,
    private val callback: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper {

    private var db: JdbcSupportSQLiteDatabase? = null

    override val writableDatabase: SupportSQLiteDatabase
        @Synchronized get() = getOrOpen()

    override val readableDatabase: SupportSQLiteDatabase
        @Synchronized get() = getOrOpen()

    override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit

    @Synchronized
    override fun close() {
        db?.close()
        db = null
    }

    private fun getOrOpen(): JdbcSupportSQLiteDatabase {
        db?.takeIf { it.isOpen }?.let { return it }
        dbFile.parentFile?.mkdirs()
        val conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")
        val opened = JdbcSupportSQLiteDatabase(conn, dbFile.absolutePath)
        callback.onConfigure(opened)
        val currentVersion = opened.version
        if (currentVersion == 0) {
            opened.beginTransaction()
            try {
                callback.onCreate(opened)
                opened.version = callback.version
                opened.setTransactionSuccessful()
            } finally {
                opened.endTransaction()
            }
        } else if (currentVersion != callback.version) {
            opened.beginTransaction()
            try {
                if (currentVersion < callback.version) {
                    callback.onUpgrade(opened, currentVersion, callback.version)
                } else {
                    callback.onDowngrade(opened, currentVersion, callback.version)
                }
                opened.version = callback.version
                opened.setTransactionSuccessful()
            } finally {
                opened.endTransaction()
            }
        }
        callback.onOpen(opened)
        db = opened
        return opened
    }
}

private class JdbcSupportSQLiteDatabase(
    private val conn: Connection,
    override val path: String?,
) : SupportSQLiteDatabase {

    private val txLock = ReentrantLock()
    private var txDepth = 0
    private var txSuccessStack = ArrayDeque<Boolean>()
    private var allNestedSucceeded = true

    override val isOpen: Boolean
        get() = !conn.isClosed

    override var version: Int
        get() = query("PRAGMA user_version").use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        set(value) {
            execSQL("PRAGMA user_version = $value")
        }

    override val maximumSize: Long
        get() = Long.MAX_VALUE

    override var pageSize: Long
        get() = query("PRAGMA page_size").use { c -> if (c.moveToFirst()) c.getLong(0) else 4096L }
        set(_) = Unit

    override val isReadOnly: Boolean
        get() = false

    override val isDbLockedByCurrentThread: Boolean
        get() = false

    override val isWriteAheadLoggingEnabled: Boolean
        get() = false

    override val isDatabaseIntegrityOk: Boolean
        get() = true

    override val attachedDbs: List<android.util.Pair<String, String>>?
        get() = null

    override fun compileStatement(sql: String): SupportSQLiteStatement =
        JdbcSupportSQLiteStatement(conn, txLock, sql)

    override fun beginTransaction() {
        txLock.lock()
        try {
            if (txDepth == 0) {
                conn.autoCommit = false
                allNestedSucceeded = true
            }
            txDepth++
            txSuccessStack.addLast(false)
        } catch (t: Throwable) {
            txLock.unlock()
            throw t
        }
    }

    override fun beginTransactionNonExclusive() = beginTransaction()

    override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) {
        beginTransaction()
        transactionListener.onBegin()
    }

    override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) =
        beginTransactionWithListener(transactionListener)

    override fun setTransactionSuccessful() {
        txLock.withLock {
            if (txSuccessStack.isNotEmpty()) {
                txSuccessStack[txSuccessStack.lastIndex] = true
            }
        }
    }

    override fun endTransaction() {
        try {
            val currentSucceeded = if (txSuccessStack.isNotEmpty()) txSuccessStack.removeLast() else false
            if (!currentSucceeded) {
                allNestedSucceeded = false
            }
            txDepth = (txDepth - 1).coerceAtLeast(0)
            if (txDepth == 0) {
                try {
                    if (allNestedSucceeded) conn.commit() else conn.rollback()
                } finally {
                    conn.autoCommit = true
                    allNestedSucceeded = true
                }
            }
        } finally {
            txLock.unlock()
        }
    }

    override fun inTransaction(): Boolean = txLock.withLock { txDepth > 0 }

    override fun yieldIfContendedSafely(): Boolean = false
    override fun yieldIfContendedSafely(sleepAfterYieldDelayMillis: Long): Boolean = false
    override fun needUpgrade(newVersion: Int): Boolean = newVersion > version
    override fun setLocale(locale: Locale) = Unit
    override fun setMaxSqlCacheSize(cacheSize: Int) = Unit

    @Synchronized
    override fun setForeignKeyConstraintsEnabled(enabled: Boolean) {
        execSQL("PRAGMA foreign_keys = ${if (enabled) "ON" else "OFF"}")
    }

    override fun enableWriteAheadLogging(): Boolean = false
    override fun disableWriteAheadLogging() = Unit
    override fun setMaximumSize(numBytes: Long): Long = numBytes

    override fun query(query: String): Cursor = query(query, emptyArray())

    override fun query(query: String, bindArgs: Array<out Any?>): Cursor = txLock.withLock {
        conn.prepareStatement(query).use { stmt ->
            bindAll(stmt, bindArgs)
            stmt.executeQuery().use { rs ->
                JdbcMatrixCursor.fromResultSet(rs)
            }
        }
    }

    override fun query(query: SupportSQLiteQuery): Cursor = query(query, null)

    override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?): Cursor {
        val collector = ArgCollector(query.argCount)
        query.bindTo(collector)
        return query(query.sql, collector.args)
    }

    override fun insert(table: String, conflictAlgorithm: Int, values: ContentValues): Long =
        throw UnsupportedOperationException("Direct ContentValues insert unused by Room")

    override fun delete(table: String, whereClause: String?, whereArgs: Array<out Any?>?): Int =
        throw UnsupportedOperationException("Direct ContentValues delete unused by Room")

    override fun update(
        table: String,
        conflictAlgorithm: Int,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<out Any?>?,
    ): Int = throw UnsupportedOperationException("Direct ContentValues update unused by Room")

    override fun execSQL(sql: String) {
        txLock.withLock {
            conn.createStatement().use { it.execute(sql) }
        }
    }

    override fun execSQL(sql: String, bindArgs: Array<out Any?>) {
        txLock.withLock {
            conn.prepareStatement(sql).use { stmt ->
                bindAll(stmt, bindArgs)
                stmt.execute()
            }
        }
    }

    override fun execPerConnectionSQL(sql: String, bindArgs: Array<out Any?>?) {
        if (bindArgs == null) execSQL(sql) else execSQL(sql, bindArgs)
    }

    override fun close() = txLock.withLock {
        if (!conn.isClosed) {
            conn.close()
        }
    }
}

private class ArgCollector(count: Int) : SupportSQLiteProgram {
    val args = arrayOfNulls<Any?>(count)

    override fun bindNull(index: Int) {
        args[index - 1] = null
    }

    override fun bindLong(index: Int, value: Long) {
        args[index - 1] = value
    }

    override fun bindDouble(index: Int, value: Double) {
        args[index - 1] = value
    }

    override fun bindString(index: Int, value: String) {
        args[index - 1] = value
    }

    override fun bindBlob(index: Int, value: ByteArray) {
        args[index - 1] = value
    }

    override fun clearBindings() {
        args.fill(null)
    }

    override fun close() = Unit
}

private class JdbcSupportSQLiteStatement(
    private val conn: Connection,
    private val txLock: ReentrantLock,
    private val sql: String,
) : SupportSQLiteStatement {

    private val bindings = LinkedHashMap<Int, Any?>()

    override fun bindNull(index: Int) {
        bindings[index] = null
    }

    override fun bindLong(index: Int, value: Long) {
        bindings[index] = value
    }

    override fun bindDouble(index: Int, value: Double) {
        bindings[index] = value
    }

    override fun bindString(index: Int, value: String) {
        bindings[index] = value
    }

    override fun bindBlob(index: Int, value: ByteArray) {
        bindings[index] = value
    }

    override fun clearBindings() {
        bindings.clear()
    }

    override fun execute() {
        txLock.withLock {
            conn.prepareStatement(sql).use { stmt ->
                applyBindings(stmt)
                stmt.execute()
            }
        }
    }

    override fun executeUpdateDelete(): Int = txLock.withLock {
        conn.prepareStatement(sql).use { stmt ->
            applyBindings(stmt)
            stmt.executeUpdate()
        }
    }

    override fun executeInsert(): Long = txLock.withLock {
        conn.prepareStatement(sql).use { stmt ->
            applyBindings(stmt)
            val affected = stmt.executeUpdate()
            if (affected <= 0) return@withLock -1L
        }
        conn.createStatement().use { rowIdStmt ->
            rowIdStmt.executeQuery("SELECT last_insert_rowid()").use { rs ->
                if (rs.next()) rs.getLong(1) else -1L
            }
        }
    }

    override fun simpleQueryForLong(): Long = txLock.withLock {
        conn.prepareStatement(sql).use { stmt ->
            applyBindings(stmt)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getLong(1) else 0L
            }
        }
    }

    override fun simpleQueryForString(): String? = txLock.withLock {
        conn.prepareStatement(sql).use { stmt ->
            applyBindings(stmt)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1) else null
            }
        }
    }

    override fun close() {
        bindings.clear()
    }

    private fun applyBindings(stmt: PreparedStatement) {
        for ((index, value) in bindings) {
            bindValue(stmt, index, value)
        }
    }
}

private fun bindAll(stmt: PreparedStatement, args: Array<out Any?>) {
    for (i in args.indices) {
        bindValue(stmt, i + 1, args[i])
    }
}

private fun bindValue(stmt: PreparedStatement, index: Int, value: Any?) {
    when (value) {
        null -> stmt.setNull(index, Types.NULL)
        is Boolean -> stmt.setLong(index, if (value) 1L else 0L)
        is Byte -> stmt.setLong(index, value.toLong())
        is Short -> stmt.setLong(index, value.toLong())
        is Int -> stmt.setLong(index, value.toLong())
        is Long -> stmt.setLong(index, value)
        is Float -> stmt.setDouble(index, value.toDouble())
        is Double -> stmt.setDouble(index, value)
        is String -> stmt.setString(index, value)
        is ByteArray -> stmt.setBytes(index, value)
        else -> stmt.setObject(index, value)
    }
}

private class JdbcMatrixCursor(
    private val columns: Array<String>,
    private val rows: List<Array<Any?>>,
) : Cursor {

    private var pos = -1
    private var closed = false
    private var extras: Bundle = Bundle()

    companion object {
        fun fromResultSet(rs: ResultSet): JdbcMatrixCursor {
            val meta = rs.metaData
            val colCount = meta.columnCount
            val cols = Array(colCount) { i -> meta.getColumnLabel(i + 1) }
            val rows = ArrayList<Array<Any?>>()
            while (rs.next()) {
                val row = Array<Any?>(colCount) { i -> rs.getObject(i + 1) }
                rows.add(row)
            }
            return JdbcMatrixCursor(cols, rows)
        }
    }

    override fun getCount(): Int = rows.size
    override fun getPosition(): Int = pos

    override fun move(offset: Int): Boolean = moveToPosition(pos + offset)

    override fun moveToPosition(position: Int): Boolean {
        if (position >= rows.size) {
            pos = rows.size
            return false
        }
        if (position < 0) {
            pos = -1
            return false
        }
        pos = position
        return true
    }

    override fun moveToFirst(): Boolean = moveToPosition(0)
    override fun moveToLast(): Boolean = moveToPosition(rows.size - 1)
    override fun moveToNext(): Boolean = moveToPosition(pos + 1)
    override fun moveToPrevious(): Boolean = moveToPosition(pos - 1)
    override fun isFirst(): Boolean = pos == 0 && rows.isNotEmpty()
    override fun isLast(): Boolean = rows.isNotEmpty() && pos == rows.size - 1
    override fun isBeforeFirst(): Boolean = rows.isEmpty() || pos < 0
    override fun isAfterLast(): Boolean = rows.isEmpty() || pos >= rows.size

    override fun getColumnIndex(columnName: String): Int {
        val exact = columns.indexOf(columnName)
        if (exact >= 0) return exact
        val stripped = columnName.substringAfterLast('.')
        return columns.indexOfFirst { it.equals(columnName, ignoreCase = true) || it.equals(stripped, ignoreCase = true) }
    }

    override fun getColumnIndexOrThrow(columnName: String): Int {
        val idx = getColumnIndex(columnName)
        if (idx < 0) throw IllegalArgumentException("Column '$columnName' does not exist")
        return idx
    }

    override fun getColumnName(columnIndex: Int): String = columns[columnIndex]
    override fun getColumnNames(): Array<String> = columns.copyOf()
    override fun getColumnCount(): Int = columns.size

    private fun valueAt(columnIndex: Int): Any? = rows[pos][columnIndex]

    override fun getBlob(columnIndex: Int): ByteArray? = valueAt(columnIndex) as? ByteArray
    override fun getString(columnIndex: Int): String? = valueAt(columnIndex)?.toString()
    override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer) = Unit

    override fun getShort(columnIndex: Int): Short =
        (valueAt(columnIndex) as? Number)?.toShort() ?: (valueAt(columnIndex) as? String)?.toShortOrNull() ?: 0

    override fun getInt(columnIndex: Int): Int =
        (valueAt(columnIndex) as? Number)?.toInt() ?: (valueAt(columnIndex) as? String)?.toIntOrNull() ?: 0

    override fun getLong(columnIndex: Int): Long =
        (valueAt(columnIndex) as? Number)?.toLong() ?: (valueAt(columnIndex) as? String)?.toLongOrNull() ?: 0L

    override fun getFloat(columnIndex: Int): Float =
        (valueAt(columnIndex) as? Number)?.toFloat() ?: (valueAt(columnIndex) as? String)?.toFloatOrNull() ?: 0f

    override fun getDouble(columnIndex: Int): Double =
        (valueAt(columnIndex) as? Number)?.toDouble() ?: (valueAt(columnIndex) as? String)?.toDoubleOrNull() ?: 0.0

    override fun getType(columnIndex: Int): Int = when (valueAt(columnIndex)) {
        null -> Cursor.FIELD_TYPE_NULL
        is Int, is Long, is Short, is Byte -> Cursor.FIELD_TYPE_INTEGER
        is Float, is Double -> Cursor.FIELD_TYPE_FLOAT
        is ByteArray -> Cursor.FIELD_TYPE_BLOB
        else -> Cursor.FIELD_TYPE_STRING
    }

    override fun isNull(columnIndex: Int): Boolean = valueAt(columnIndex) == null
    @Suppress("OVERRIDE_DEPRECATION")
    override fun deactivate() = Unit
    @Suppress("OVERRIDE_DEPRECATION")
    override fun requery(): Boolean = false
    override fun close() {
        closed = true
    }

    override fun isClosed(): Boolean = closed
    override fun registerContentObserver(observer: ContentObserver) = Unit
    override fun unregisterContentObserver(observer: ContentObserver) = Unit
    override fun registerDataSetObserver(observer: DataSetObserver) = Unit
    override fun unregisterDataSetObserver(observer: DataSetObserver) = Unit
    override fun setNotificationUri(cr: android.content.ContentResolver?, uri: Uri?) = Unit
    override fun getNotificationUri(): Uri? = null
    override fun getWantsAllOnMoveCalls(): Boolean = false
    override fun setExtras(extras: Bundle?) {
        this.extras = extras ?: Bundle()
    }
    override fun getExtras(): Bundle = extras
    override fun respond(extras: Bundle?): Bundle = Bundle()
}
