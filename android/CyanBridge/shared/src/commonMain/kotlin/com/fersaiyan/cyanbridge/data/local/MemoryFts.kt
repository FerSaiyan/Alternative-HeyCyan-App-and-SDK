package com.fersaiyan.cyanbridge.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlin.concurrent.Volatile

/**
 * The full-text index over memory_chunks (`memory_chunks_fts`, external content, kept in sync by triggers).
 *
 * Android's framework SQLite has no FTS5 (every Device Run phone, Android 14-16, logged "no such module: fts5"), so on
 * Android the index is FTS4; iOS and the JVM tests use a bundled SQLite with FTS5. [ensure] creates whichever the
 * database supports and records it in [module]; the search SQL here matches it. Match expressions must use only
 * syntax both modules share: space-separated terms (implicit AND), `term*` prefixes and uppercase `OR`.
 */
object MemoryFts {
    enum class Module { FTS5, FTS4 }

    @Volatile
    var module: Module = Module.FTS5

    /** Rows of memory_chunks matching `?1`, best first, at most `?2`; with [snippet], also `snippet` and `rank` columns. */
    fun searchSql(snippet: Boolean): String = when (module) {
        Module.FTS5 -> """
            SELECT mc.*${if (snippet) ", snippet(memory_chunks_fts, 0, '[', ']', '…', 12) AS snippet, bm25(memory_chunks_fts) AS rank" else ""}
            FROM memory_chunks mc
            JOIN memory_chunks_fts ON mc.id = memory_chunks_fts.rowid
            WHERE memory_chunks_fts MATCH ?
            ORDER BY bm25(memory_chunks_fts)
            LIMIT ?
        """.trimIndent()
        // FTS4 has no bm25: rank by the number of matched terms (more is better; negated so lower ranks first, as bm25).
        Module.FTS4 -> """
            SELECT mc.*${if (snippet) ", snippet(memory_chunks_fts, '[', ']', '…', 0, 12) AS snippet, -length(offsets(memory_chunks_fts)) AS rank" else ""}
            FROM memory_chunks mc
            JOIN memory_chunks_fts ON mc.id = memory_chunks_fts.docid
            WHERE memory_chunks_fts MATCH ?
            ORDER BY -length(offsets(memory_chunks_fts))
            LIMIT ?
        """.trimIndent()
    }

    // Byte-identical to the statements earlier versions ran in MIGRATION_4_5 (SQLite stores the text in sqlite_master).
    private val FTS5_DDL = listOf(
        """
        CREATE VIRTUAL TABLE IF NOT EXISTS memory_chunks_fts
        USING fts5(text, content='memory_chunks', content_rowid='id')
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS memory_chunks_ai
        AFTER INSERT ON memory_chunks
        BEGIN
            INSERT INTO memory_chunks_fts(rowid, text)
            VALUES (new.id, new.text);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS memory_chunks_ad
        AFTER DELETE ON memory_chunks
        BEGIN
            INSERT INTO memory_chunks_fts(memory_chunks_fts, rowid, text)
            VALUES('delete', old.id, old.text);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS memory_chunks_au
        AFTER UPDATE ON memory_chunks
        BEGIN
            INSERT INTO memory_chunks_fts(memory_chunks_fts, rowid, text)
            VALUES('delete', old.id, old.text);
            INSERT INTO memory_chunks_fts(rowid, text)
            VALUES (new.id, new.text);
        END
        """.trimIndent(),
    )

    // FTS4 external content: rows leave the index BEFORE they change in memory_chunks (FTS4 reads the old text from it).
    private val FTS4_DDL = listOf(
        "CREATE VIRTUAL TABLE IF NOT EXISTS memory_chunks_fts USING fts4(content=\"memory_chunks\", text)",
        """
        CREATE TRIGGER IF NOT EXISTS memory_chunks_bd
        BEFORE DELETE ON memory_chunks
        BEGIN
            DELETE FROM memory_chunks_fts WHERE docid = old.id;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS memory_chunks_bu
        BEFORE UPDATE ON memory_chunks
        BEGIN
            DELETE FROM memory_chunks_fts WHERE docid = old.id;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS memory_chunks_ai
        AFTER INSERT ON memory_chunks
        BEGIN
            INSERT INTO memory_chunks_fts(docid, text) VALUES (new.id, new.text);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS memory_chunks_au
        AFTER UPDATE ON memory_chunks
        BEGIN
            INSERT INTO memory_chunks_fts(docid, text) VALUES (new.id, new.text);
        END
        """.trimIndent(),
    )

    private val TRIGGERS = listOf("memory_chunks_ai", "memory_chunks_ad", "memory_chunks_au", "memory_chunks_bd", "memory_chunks_bu")

    /** [ensure] on a driver connection (iOS, JVM tests). */
    fun ensure(connection: SQLiteConnection) = ensure(
        existingSql = {
            connection.prepare("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'memory_chunks_fts'")
                .use { st -> if (st.step()) st.getText(0) else null }
        },
        exec = { sql -> connection.execSQL(sql) },
    )

    /**
     * Makes sure the index exists (FTS5, else FTS4) and sets [module]. [existingSql] returns the CREATE statement of
     * memory_chunks_fts or null; [exec] runs one statement and throws on failure. A newly created index is rebuilt from
     * memory_chunks, so rows written while it was missing become searchable.
     */
    fun ensure(existingSql: () -> String?, exec: (String) -> Unit) {
        existingSql()?.let { sql ->
            module = if (sql.contains("fts5", ignoreCase = true)) Module.FTS5 else Module.FTS4
            return
        }
        // Triggers left from a failed earlier attempt would point at the missing table and break every insert.
        TRIGGERS.forEach { exec("DROP TRIGGER IF EXISTS $it") }
        val created = runCatching {
            FTS5_DDL.forEach(exec)
            Module.FTS5
        }.recoverCatching {
            TRIGGERS.forEach { exec("DROP TRIGGER IF EXISTS $it") }
            exec("DROP TABLE IF EXISTS memory_chunks_fts")
            FTS4_DDL.forEach(exec)
            Module.FTS4
        }.getOrThrow()
        exec("INSERT INTO memory_chunks_fts(memory_chunks_fts) VALUES('rebuild')")
        module = created
    }
}
