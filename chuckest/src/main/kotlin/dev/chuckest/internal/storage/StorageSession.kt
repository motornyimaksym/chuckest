package dev.chuckest.internal.storage

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.util.concurrent.atomic.AtomicLong

/** All diagnostic traffic lives outside Android cloud and device-transfer backups. */
internal object StoragePaths {
    fun root(context: Context): File = File(checkNotNull(context.noBackupFilesDir) { "No private non-backup storage is available" }, "chuckest").apply {
        check(isDirectory || mkdirs()) { "Cannot create inspector storage" }
    }
    fun database(context: Context): File = File(root(context), InspectorDatabase.DATABASE_NAME)
    fun payloads(context: Context): File = File(root(context), InspectorDatabase.PAYLOAD_DIR_NAME)

    fun databaseContext(context: Context): Context = object : ContextWrapper(context.applicationContext ?: context) {
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File {
            require(name == InspectorDatabase.DATABASE_NAME)
            return database(baseContext)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openDatabase(getDatabasePath(name).absolutePath, factory, SQLiteDatabase.CREATE_IF_NECESSARY, errorHandler)
    }
}

/**
 * Recovery runs only when the first store opens a storage session. A session
 * lock excludes another process; leases prevent recovery while any store can
 * still write. The last closed store releases ownership. No recovery runs on
 * ordinary UI/export reader opens during a live capture session.
 */
internal object StorageSessions {
    private class State(val channel: FileChannel, val lock: FileLock) {
        var leases = 1
        val ids = AtomicLong()
    }
    private val sessions = HashMap<String, State>()

    fun acquire(context: Context, recover: () -> Unit): Closeable = synchronized(sessions) {
        val root = StoragePaths.root(context)
        val key = root.canonicalPath
        val existing = sessions[key]
        if (existing != null) {
            existing.leases++
        } else {
            val channel = RandomAccessFile(File(root, "session.lock"), "rw").channel
            var lock: FileLock? = null
            try {
                lock = channel.tryLock() ?: error("Inspector storage is owned by another process")
                // Discard legacy diagnostic data rather than leaving backup-eligible copies.
                val legacy = context.getDatabasePath(InspectorDatabase.DATABASE_NAME)
                if (legacy.canonicalPath != StoragePaths.database(context).canonicalPath) {
                    check(SQLiteDatabase.deleteDatabase(legacy) || !legacy.exists()) { "Cannot retire legacy inspector database" }
                    val oldPayloads = File(context.filesDir, InspectorDatabase.PAYLOAD_DIR_NAME)
                    check(!oldPayloads.exists() || oldPayloads.deleteRecursively()) { "Cannot retire legacy inspector payloads" }
                }
                recover()
                sessions[key] = State(channel, lock)
            } catch (failure: Throwable) {
                lock?.release()
                channel.close()
                throw failure
            }
        }
        object : Closeable {
            private var closed = false
            override fun close() = synchronized(sessions) {
                if (!closed) {
                    closed = true
                    val state = sessions.getValue(key)
                    if (--state.leases == 0) {
                        sessions.remove(key)
                        try { state.lock.release() } finally { state.channel.close() }
                    }
                }
            }
        }
    }

    fun ids(context: Context, persistedMax: Long): AtomicLong = synchronized(sessions) {
        sessions.getValue(StoragePaths.root(context).canonicalPath).ids.apply {
            if (get() < persistedMax) set(persistedMax)
        }
    }
}
