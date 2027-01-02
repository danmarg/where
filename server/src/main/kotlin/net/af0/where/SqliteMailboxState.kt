package net.af0.where

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue

/**
 * SQLite-backed mailbox store: one database file, in this process. See docs/sqlite-mailbox-store.md.
 *
 * All writes go through one connection, one transaction at a time; reads use a few read-only
 * connections, which WAL mode lets run alongside the writer. `synchronous=FULL` means that a post
 * is on disk when [postResult] returns.
 *
 * [externalCheckpoints]: Litestream replicates the file and does all checkpointing, so SQLite's own
 * is turned off (one between Litestream's would make it miss WAL frames). Without Litestream it
 * must stay on, or the WAL grows forever.
 */
class SqliteMailboxState(
    private val path: Path,
    externalCheckpoints: Boolean = false,
    private val limiter: InProcessRateLimiter = InProcessRateLimiter(),
    private val clock: () -> Long = System::currentTimeMillis,
) : MailboxStore {
    private val writeLock = Any()
    private val writer: Connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
    private val readers = ArrayBlockingQueue<Connection>(READERS)

    /**
     * Kept both in the database and in a [generationFile] beside it, which isn't backed up. A
     * restored or copied-in database has no file with the same value, and gets a new generation;
     * a restart keeps it. So whatever restores a backup must delete that file first.
     */
    override val generation: String

    init {
        try {
            writer.createStatement().use { st ->
                // Only takes effect before the first table exists (and before WAL mode creates the file).
                st.execute("PRAGMA auto_vacuum = INCREMENTAL")
                // First of the settings: Litestream takes short write locks of its own.
                st.execute("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS")
                val mode = st.executeQuery("PRAGMA journal_mode = WAL").use { it.next() && it.getString(1) == "wal" }
                check(mode) { "SQLite could not switch to WAL mode" }
                st.execute("PRAGMA synchronous = FULL")
                st.execute("PRAGMA secure_delete = ON")
                if (externalCheckpoints) st.execute("PRAGMA wal_autocheckpoint = 0")
            }
            createSchema()
            generation = openGeneration()
            repeat(READERS) {
                readers.add(
                    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").also { c ->
                        c.createStatement().use { st ->
                            st.execute("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS")
                            st.execute("PRAGMA query_only = ON")
                        }
                    },
                )
            }
        } catch (e: Throwable) {
            readers.forEach { it.close() }
            writer.close()
            throw e
        }
    }

    private fun createSchema() =
        write { c ->
            when (val version = c.queryLong("PRAGMA user_version")) {
                0L ->
                    c.createStatement().use { st ->
                        SCHEMA.forEach { st.execute(it) }
                        st.execute("PRAGMA user_version = $SCHEMA_VERSION")
                    }
                SCHEMA_VERSION -> {}
                else -> error("Unknown mailbox database version $version")
            }
        }

    // ---------------------------------------------------------------------------
    // Generation
    // ---------------------------------------------------------------------------

    private val generationFile: Path get() = path.resolveSibling("${path.fileName}$GENERATION_FILE_SUFFIX")

    private fun openGeneration(): String {
        val stored = getMeta(META_GENERATION)
        val beside = if (Files.exists(generationFile)) Files.readString(generationFile).trim() else null
        if (stored != null && stored == beside) return stored
        val new = "sqlite-${UUID.randomUUID()}"
        // The database first: after a crash in between, the file doesn't match and it changes again.
        write {
            it.putMeta(META_GENERATION, new)
            // Brought back from a backup, it may lack writes that DynamoDB has: fill it in again
            // before it serves. (A store that had replaced DynamoDB has nothing to be filled from.)
            if (stored != null && it.meta(META_ROLE) != Role.ALONE.name) it.putMeta(META_ROLE, Role.STALE.name)
        }
        writeDurably(generationFile, new)
        val what = if (stored == null) "New SQLite mailbox store" else "SQLite mailbox store was restored or moved"
        LoggerFactory.getLogger("Server").warn("$what: clients will re-send their kept frames")
        return new
    }

    private fun writeDurably(
        file: Path,
        text: String,
    ) {
        val tmp = file.resolveSibling("${file.fileName}.tmp")
        FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use {
            it.write(ByteBuffer.wrap(text.toByteArray()))
            it.force(true)
        }
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
    }

    // ---------------------------------------------------------------------------
    // First fill (see DynamoImport)
    // ---------------------------------------------------------------------------

    /** False for a new database until [markInitialized]: not yet filled, or an import that died halfway. */
    internal val initialized: Boolean get() = getMeta(META_INITIALIZED) != null

    /** Accepts the store's contents as complete; [how] is only a note. */
    internal fun markInitialized(how: String) = write { it.putMeta(META_INITIALIZED, how) }

    /**
     * What the store was last used as. It decides whether it can be trusted to serve, and whether
     * DynamoDB can (docs/sqlite-mailbox-store.md, Migration).
     */
    internal enum class Role {
        /** Nothing known: new, restored from a backup, or the server ran without it. Lacks writes. */
        STALE,

        /** Mirrors DynamoDB, which serves. A failed write is only logged, so it may lack some. */
        SHADOW,

        /** Serves, with every write in DynamoDB too: either can take over from the other. */
        PRIMARY,

        /** Serves on its own; what's in DynamoDB is out of date. */
        ALONE,
    }

    internal var role: Role
        get() = getMeta(META_ROLE)?.let { Role.valueOf(it) } ?: Role.STALE
        set(value) = write { it.putMeta(META_ROLE, value.name) }

    /** Empties a store whose import didn't finish. Never one that is [initialized]. */
    internal fun clearForImport() {
        check(!initialized) { "Refusing to import into a store that is already in use" }
        write { c ->
            c.update("DELETE FROM messages") {}
            c.update("DELETE FROM received_ids") {}
        }
    }

    internal class ImportedMessage(
        val token: String,
        val msgId: String,
        val postedAtMs: Long,
        val expiresAtSec: Long,
        val payload: String,
    )

    internal class ImportedReceivedId(val token: String, val msgId: String, val expiresAtSec: Long)

    /** Adds the rows that aren't there yet, and returns how many that was. */
    internal fun importMessages(rows: List<ImportedMessage>): Int =
        write { c ->
            c.prepareStatement("$INSERT_MESSAGE ON CONFLICT (token, msg_id) DO NOTHING").use { st ->
                rows.sumOf { r ->
                    st.bind(r.token, r.msgId, r.postedAtMs, r.expiresAtSec, r.payload)
                    st.executeUpdate()
                }
            }
        }

    /** Like [importMessages]. */
    internal fun importReceivedIds(rows: List<ImportedReceivedId>): Int =
        write { c ->
            c.prepareStatement("$INSERT_RECEIVED_ID ON CONFLICT (token, msg_id) DO NOTHING").use { st ->
                rows.sumOf { r ->
                    st.bind(r.token, r.msgId, r.expiresAtSec)
                    st.executeUpdate()
                }
            }
        }

    /** Every live message of [token] as stored, in delivery order; for comparing stores. Not rate-limited. */
    internal fun livePayloads(token: String): List<String> =
        read { c ->
            c.prepareStatement(
                "SELECT payload FROM messages INDEXED BY messages_by_time WHERE token = ? AND expires_at > ? ORDER BY posted_at, id",
            ).use { st ->
                st.bind(token, clock() / 1000)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    internal fun messageCount(): Long = read { it.queryLong("SELECT count(*) FROM messages") }

    internal fun receivedIdCount(): Long = read { it.queryLong("SELECT count(*) FROM received_ids") }

    // ---------------------------------------------------------------------------
    // MailboxStore
    // ---------------------------------------------------------------------------

    override fun checkIpRateLimit(
        ip: String,
        kind: RequestKind,
    ) = limiter.checkIp(ip, kind)

    override fun postResult(
        token: String,
        payload: JsonElement,
        msgId: String?,
    ): PostResult {
        if (!limiter.checkPost(token)) return PostResult.REJECTED
        val now = clock()
        val nowSec = now / 1000
        val expiresAt = (now + messageTtlMs(payload)) / 1000
        // A null msgId means "no idempotency requested" (never over HTTP): a fresh row, no dedup record.
        val id = msgId ?: UUID.randomUUID().toString()
        val body = payload.toString()
        return write { c ->
            if (msgId != null) {
                // Unlike DynamoDB's check, which also matched records its lazy TTL sweep hadn't
                // removed yet, this dedups exactly as long as §10.2 says.
                if (c.exists("SELECT 1 FROM received_ids WHERE token = ? AND msg_id = ? AND expires_at > ?", token, id, nowSec)) {
                    return@write PostResult.DUPLICATE
                }
                // The dedup record expires long before the message: a retry of a message still queued
                // must not queue it twice, or reset its place, or be refused because the queue is full.
                if (c.exists("SELECT 1 FROM messages WHERE token = ? AND msg_id = ? AND expires_at > ?", token, id, nowSec)) {
                    c.putReceivedId(token, id, now)
                    return@write PostResult.DUPLICATE
                }
            }
            val depth =
                c.queryLong(
                    "SELECT count(*) FROM (SELECT 1 FROM messages INDEXED BY messages_live " +
                        "WHERE token = ? AND expires_at > ? LIMIT $MAX_QUEUE_DEPTH)",
                    token,
                    nowSec,
                )
            // Before any write, so the refused msgId can be retried.
            if (depth >= MAX_QUEUE_DEPTH) return@write PostResult.REJECTED
            // At most an expired row that evict() hasn't removed yet; the check above ruled out a live one.
            c.update("DELETE FROM messages WHERE token = ? AND msg_id = ?") { it.bind(token, id) }
            c.update(INSERT_MESSAGE) { it.bind(token, id, now, expiresAt, body) }
            if (msgId != null) c.putReceivedId(token, id, now)
            PostResult.STORED
        }
    }

    private fun Connection.putReceivedId(
        token: String,
        msgId: String,
        nowMs: Long,
    ) = update(UPSERT_RECEIVED_ID) { it.bind(token, msgId, (nowMs + RECEIVED_IDS_TTL_MS) / 1000) }

    override fun drain(token: String): List<JsonElement>? {
        if (!limiter.checkGet(token)) return null
        val messages = mutableListOf<JsonElement>()
        val corrupt = mutableListOf<Long>()
        read { c ->
            // No LIMIT: rows are read one at a time, and a run of malformed ones must not hide the
            // valid messages behind it. Ties in posted_at go by id, the order they were posted in.
            c.prepareStatement(
                "SELECT id, payload FROM messages INDEXED BY messages_by_time " +
                    "WHERE token = ? AND expires_at > ? ORDER BY posted_at, id",
            ).use { st ->
                st.bind(token, clock() / 1000)
                st.executeQuery().use { rs ->
                    while (messages.size < MAX_MESSAGES_PER_POLL && rs.next()) {
                        val message = runCatching { Json.parseToJsonElement(rs.getString(2)) }.getOrNull()
                        if (message != null) messages.add(message) else corrupt.add(rs.getLong(1))
                    }
                }
            }
        }
        if (corrupt.isNotEmpty()) removeCorrupt(corrupt)
        return messages
    }

    /** Payloads are parsed before they're stored, so this is disk corruption or a bug. Never fails the poll. */
    private fun removeCorrupt(ids: List<Long>) {
        val log = LoggerFactory.getLogger("Server")
        log.warn("Removing {} malformed mailbox items", ids.size)
        try {
            // ids can be reused after a delete, but only by a row that parses: check again.
            write { c ->
                for (id in ids) {
                    val payload =
                        c.prepareStatement("SELECT payload FROM messages WHERE id = ?").use { st ->
                            st.bind(id)
                            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                        } ?: continue
                    if (runCatching { Json.parseToJsonElement(payload) }.isFailure) {
                        c.update("DELETE FROM messages WHERE id = ?") { it.bind(id) }
                    }
                }
            }
        } catch (e: Exception) {
            log.warn("Could not remove malformed mailbox items: {}", e.javaClass.simpleName)
        }
    }

    override fun deleteById(
        token: String,
        msgId: String,
    ): Boolean = deleteByIds(token, listOf(msgId)) > 0

    override fun deleteByIds(
        token: String,
        msgIds: List<String>,
    ): Int =
        write { c ->
            c.prepareStatement("DELETE FROM messages WHERE token = ? AND msg_id = ?").use { st ->
                msgIds.sumOf { id ->
                    st.bind(token, id)
                    st.executeUpdate()
                }
            }
        }

    override fun evict() {
        limiter.evict()
        val nowSec = clock() / 1000
        // In batches, so that posts waiting for the write lock get their turn in between.
        evictInBatches("DELETE FROM messages WHERE id IN (SELECT id FROM messages WHERE expires_at <= ? LIMIT $EVICT_BATCH)", nowSec)
        evictInBatches(
            "DELETE FROM received_ids WHERE (token, msg_id) IN " +
                "(SELECT token, msg_id FROM received_ids WHERE expires_at <= ? LIMIT $EVICT_BATCH)",
            nowSec,
        )
        releaseFreePages()
    }

    private fun evictInBatches(
        sql: String,
        nowSec: Long,
    ) {
        do {
            val deleted = write { c -> c.update(sql) { it.bind(nowSec) } }
        } while (deleted == EVICT_BATCH)
    }

    /**
     * Gives space back to the file system once a good part of the file is free. Free pages are
     * normally reused by the next posts, and releasing them moves others, which Litestream would
     * then have to upload. (Their content is already zeroed: secure_delete.)
     */
    private fun releaseFreePages() {
        synchronized(writeLock) {
            val free = writer.queryLong("PRAGMA freelist_count")
            if (free < MIN_FREE_PAGES || free * 4 < writer.queryLong("PRAGMA page_count")) return
            // executeUpdate, which runs the statement to the end: it frees one page per step, and
            // execute() takes only the first.
            writer.createStatement().use { it.executeUpdate("PRAGMA incremental_vacuum($MIN_FREE_PAGES)") }
        }
    }

    override fun close() {
        synchronized(writeLock) {
            if (writer.isClosed) return
            writer.close()
        }
        // Waits for reads in flight.
        repeat(READERS) { readers.poll(1, java.util.concurrent.TimeUnit.SECONDS)?.close() }
    }

    // ---------------------------------------------------------------------------
    // JDBC helpers
    // ---------------------------------------------------------------------------

    /**
     * Runs [block] in a transaction that takes the write lock up front: one that starts with a read
     * would fail with SQLITE_BUSY if Litestream wrote in between.
     */
    private fun <T> write(block: (Connection) -> T): T =
        synchronized(writeLock) {
            writer.exec("BEGIN IMMEDIATE")
            try {
                val result = block(writer)
                writer.exec("COMMIT")
                result
            } catch (e: Throwable) {
                // Fails if SQLite already rolled back by itself (e.g. disk full).
                runCatching { writer.exec("ROLLBACK") }
                throw e
            }
        }

    private fun <T> read(block: (Connection) -> T): T {
        val c = readers.take()
        try {
            return block(c)
        } finally {
            readers.add(c)
        }
    }

    private fun getMeta(key: String): String? = synchronized(writeLock) { writer.meta(key) }

    private fun Connection.meta(key: String): String? =
        prepareStatement("SELECT value FROM store_meta WHERE key = ?").use { st ->
            st.bind(key)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    private fun Connection.putMeta(
        key: String,
        value: String,
    ) {
        update("INSERT INTO store_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = excluded.value") {
            it.bind(key, value)
        }
    }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.update(
        sql: String,
        bind: (PreparedStatement) -> Unit,
    ): Int =
        prepareStatement(sql).use {
            bind(it)
            it.executeUpdate()
        }

    private fun Connection.exists(
        sql: String,
        vararg args: Any,
    ): Boolean =
        prepareStatement(sql).use { st ->
            st.bind(*args)
            st.executeQuery().use { it.next() }
        }

    private fun Connection.queryLong(
        sql: String,
        vararg args: Any,
    ): Long =
        prepareStatement(sql).use { st ->
            st.bind(*args)
            st.executeQuery().use { rs ->
                check(rs.next()) { "no row" }
                rs.getLong(1)
            }
        }

    private fun PreparedStatement.bind(vararg args: Any) {
        args.forEachIndexed { i, arg ->
            when (arg) {
                is String -> setString(i + 1, arg)
                is Long -> setLong(i + 1, arg)
                else -> error("unsupported argument type ${arg::class.simpleName}")
            }
        }
    }

    internal companion object {
        /** See [generation]. The Litestream entrypoint deletes `<database>.generation` before a restore. */
        const val GENERATION_FILE_SUFFIX = ".generation"

        private const val READERS = 4
        private const val BUSY_TIMEOUT_MS = 5_000
        private const val EVICT_BATCH = 1_000
        private const val MIN_FREE_PAGES = 1_000L
        private const val SCHEMA_VERSION = 1L
        private const val META_GENERATION = "generation"
        private const val META_INITIALIZED = "initialized"
        private const val META_ROLE = "role"

        private const val INSERT_MESSAGE =
            "INSERT INTO messages (token, msg_id, posted_at, expires_at, payload) VALUES (?, ?, ?, ?, ?)"
        private const val INSERT_RECEIVED_ID = "INSERT INTO received_ids (token, msg_id, expires_at) VALUES (?, ?, ?)"
        private const val UPSERT_RECEIVED_ID =
            "$INSERT_RECEIVED_ID ON CONFLICT (token, msg_id) DO UPDATE SET expires_at = excluded.expires_at"

        private val SCHEMA =
            listOf(
                """
                CREATE TABLE messages (
                  id         INTEGER PRIMARY KEY,
                  token      TEXT    NOT NULL,
                  msg_id     TEXT    NOT NULL,
                  posted_at  INTEGER NOT NULL, -- ms
                  expires_at INTEGER NOT NULL, -- s
                  payload    TEXT    NOT NULL,
                  UNIQUE (token, msg_id)
                )
                """.trimIndent(),
                "CREATE INDEX messages_by_time ON messages (token, posted_at)",
                "CREATE INDEX messages_live ON messages (token, expires_at)",
                "CREATE INDEX messages_by_expiry ON messages (expires_at)",
                """
                CREATE TABLE received_ids (
                  token      TEXT    NOT NULL,
                  msg_id     TEXT    NOT NULL,
                  expires_at INTEGER NOT NULL, -- s
                  PRIMARY KEY (token, msg_id)
                ) WITHOUT ROWID
                """.trimIndent(),
                "CREATE INDEX received_ids_by_expiry ON received_ids (expires_at)",
                "CREATE TABLE store_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
            )
    }
}
