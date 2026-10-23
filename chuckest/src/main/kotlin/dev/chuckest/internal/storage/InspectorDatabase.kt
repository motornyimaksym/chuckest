package dev.chuckest.internal.storage

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper

/**
 * Platform [SQLiteOpenHelper] for the inspector (no Room).
 *
 * Owns the `transactions` table (metadata, state, ordering/search fields and
 * payload-file references) and its indexes. Schema versioning is explicit:
 *
 * - upgrade to a newer version is a **documented destructive migration**
 * (drop and recreate), mirroring the pinned upstream's
 * `fallbackToDestructiveMigration`; no data migration from an upstream
 * `chucker.db` is promised;
 * - downgrade is unsupported and fails fast with
 * [IllegalStateException] rather than losing data silently.
 *
 * All SQL statements here use `?` bound arguments; table and column names are
 * constants.
 *
 * corruption is surfaced, not silently repaired. The platform default
 * error handler deletes the database file and retries with an empty one, which
 * would drop the whole capture history without the user ever seeing a problem
 * (the pinned upstream inherits the same default through Room). Here a
 * [FailingErrorHandler] re-throws so the inspector can show its error state
 * and the user can recover explicitly (delete the corrupt file / retry).
 */
internal class InspectorDatabase(context: Context) :
    SQLiteOpenHelper(
        StoragePaths.databaseContext(context),
        DATABASE_NAME,
        null,
        DATABASE_VERSION,
        FailingErrorHandler(),
    ) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                requestDate INTEGER,
                responseDate INTEGER,
                tookMs INTEGER,
                protocol TEXT,
                method TEXT,
                url TEXT,
                hostIp TEXT,
                host TEXT,
                path TEXT,
                scheme TEXT,
                responseTlsVersion TEXT,
                responseCipherSuite TEXT,
                requestPayloadSize INTEGER,
                requestContentType TEXT,
                requestHeaders TEXT,
                requestHeadersSize INTEGER,
                requestBody TEXT,
                isRequestBodyEncoded INTEGER NOT NULL DEFAULT 0,
                requestRawPath TEXT,
                responseCode INTEGER,
                responseMessage TEXT,
                error TEXT,
                responsePayloadSize INTEGER,
                responseContentType TEXT,
                responseHeaders TEXT,
                responseHeadersSize INTEGER,
                responseBody TEXT,
                isResponseBodyEncoded INTEGER NOT NULL DEFAULT 0,
                responseRawPath TEXT,
                responseImage BLOB,
                graphQlDetected INTEGER NOT NULL DEFAULT 0,
                graphQlOperationName TEXT
            )
            """.trimIndent(),
        )
        // Indexes for the list ordering and the numeric code search.
        db.execSQL("CREATE INDEX idx_${TABLE}_requestDate ON $TABLE (requestDate DESC, id DESC)")
        db.execSQL("CREATE INDEX idx_${TABLE}_responseCode ON $TABLE (responseCode)")
        db.execSQL("CREATE INDEX idx_${TABLE}_path ON $TABLE (path)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion < newVersion) {
            "Schema downgrade from $oldVersion to $newVersion is unsupported; " +
                "wipe the inspector database instead"
        }
        // Documented destructive migration: capture history is diagnostic data,
        // and there is no upstream-data migration promise (F025 / ARCHITECTURE).
        db.execSQL("DROP TABLE IF EXISTS $TABLE")
        onCreate(db)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException(
            "Downgrade from schema $oldVersion to $newVersion is unsupported"
        )
    }

    /**
     * Corruption surfaces as an exception instead of the platform default
     * "delete the file and start empty" (see class KDoc). Throwing from
     * [onCorruption] makes the open fail so the inspector can show its error
     * state; the corrupt file stays on disk until the user recovers it
     * (delete the file, retry).
     */
    private class FailingErrorHandler : DatabaseErrorHandler {
        override fun onCorruption(database: SQLiteDatabase) {
            throw SQLiteException(
                "Inspector database ${database.path} is corrupt; " +
                    "delete the database file and retry"
            )
        }
    }

    internal companion object {
        const val DATABASE_NAME = "chuckest.db"
        const val DATABASE_VERSION = 1
        const val TABLE = "transactions"
        /** Relative payload file names must match `tx_<id>.req` / `tx_<id>.resp`. */
        const val PAYLOAD_DIR_NAME = "chuckest_payloads"
    }
}
