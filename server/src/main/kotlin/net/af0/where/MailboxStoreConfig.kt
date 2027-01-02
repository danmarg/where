package net.af0.where

import net.af0.where.SqliteMailboxState.Role
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

private val log = LoggerFactory.getLogger("Server")

internal const val DEFAULT_SQLITE_PATH = "/data/mailbox.db"

/**
 * The mailbox store the environment asks for. `MAILBOX_STORE` is `dynamo`, `sqlite` or `memory`;
 * unset, it's DynamoDB when AWS credentials are configured and otherwise in-memory (local dev).
 *
 * `MAILBOX_MIRROR` names the other persistent store, to keep in step with it (docs/sqlite-mailbox-store.md):
 * - `MAILBOX_STORE=dynamo` `MAILBOX_MIRROR=sqlite`: SQLite in shadow.
 * - `MAILBOX_STORE=sqlite` `MAILBOX_MIRROR=dynamo`: SQLite serves, and DynamoDB can take over again.
 *
 * For SQLite:
 * - `MAILBOX_SQLITE_PATH`: the database file, default [DEFAULT_SQLITE_PATH].
 * - `MAILBOX_SQLITE_EXTERNAL_CHECKPOINTS=true`: Litestream runs alongside and owns checkpointing.
 * - AWS credentials: whenever the database may lack messages that DynamoDB has (it's new, was only
 *   a shadow, or came from a backup), they're copied over before it's used.
 * - `MAILBOX_SQLITE_START_EMPTY=true`: start a new database empty instead. Required on Fly when
 *   there are no AWS credentials, so a lost volume or a forgotten secret can't pass unnoticed.
 */
internal fun openMailboxStore(
    env: Map<String, String>,
    clock: () -> Long = System::currentTimeMillis,
    onStartFailure: (Throwable) -> Unit = { exitProcess(1) },
): MailboxStore {
    val onFly = env["FLY_APP_NAME"] != null
    val hasAws = env["AWS_ACCESS_KEY_ID"] != null
    val mirror = env["MAILBOX_MIRROR"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    return when (val kind = env["MAILBOX_STORE"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: if (hasAws) "dynamo" else "memory") {
        "sqlite" -> {
            require(mirror == null || mirror == "dynamo") { "MAILBOX_MIRROR '$mirror' doesn't go with MAILBOX_STORE=sqlite" }
            openSqliteStore(env, onFly, hasAws, mirrored = mirror != null, clock, onStartFailure)
        }
        "dynamo" -> {
            require(mirror == null || mirror == "sqlite") { "MAILBOX_MIRROR '$mirror' doesn't go with MAILBOX_STORE=dynamo" }
            if (mirror == null) openDynamoOnly(env, clock) else openShadowed(env, onFly, clock, onStartFailure)
        }
        "memory" -> {
            require(mirror == null) { "MAILBOX_MIRROR doesn't go with MAILBOX_STORE=memory" }
            openInMemoryStore(onFly)
        }
        else -> error("Unknown MAILBOX_STORE '$kind': expected dynamo, sqlite or memory")
    }
}

private fun openInMemoryStore(onFly: Boolean): MailboxStore {
    // On Fly, a missing secret must not silently fall back to a store that loses every message on
    // each auto-stop.
    check(!onFly) { "A persistent store is required in production (FLY_APP_NAME is set): AWS_ACCESS_KEY_ID or MAILBOX_STORE=sqlite" }
    log.info("Using in-memory store")
    return InMemoryMailboxState()
}

private fun dynamoClient(env: Map<String, String>) =
    createDynamoDbClient(
        accessKeyId = env["AWS_ACCESS_KEY_ID"] ?: error("AWS_ACCESS_KEY_ID is required for DynamoDB"),
        secretAccessKey = env["AWS_SECRET_ACCESS_KEY"] ?: error("AWS_SECRET_ACCESS_KEY is required when AWS_ACCESS_KEY_ID is set"),
        region = env["AWS_REGION"] ?: error("AWS_REGION is required when AWS_ACCESS_KEY_ID is set"),
        // The SDKs' usual variable; for DynamoDB Local.
        endpointOverride = env["AWS_ENDPOINT_URL_DYNAMODB"],
    )

private fun openDynamoStore(
    env: Map<String, String>,
    clock: () -> Long,
) = DynamoMailboxState(
    dynamoClient(env),
    compactPayloads = env["MAILBOX_COMPACT_PAYLOADS"]?.toBoolean() ?: false,
    maxReadUnits = parseThroughputUnits("MAILBOX_MAX_READ_UNITS", env["MAILBOX_MAX_READ_UNITS"]),
    maxWriteUnits = parseThroughputUnits("MAILBOX_MAX_WRITE_UNITS", env["MAILBOX_MAX_WRITE_UNITS"]),
    clock = clock,
)

private fun sqlitePath(env: Map<String, String>) = Path.of(env["MAILBOX_SQLITE_PATH"]?.takeIf { it.isNotBlank() } ?: DEFAULT_SQLITE_PATH)

private fun openSqlite(
    env: Map<String, String>,
    onFly: Boolean,
    clock: () -> Long,
): SqliteMailboxState {
    val path = sqlitePath(env)
    if (onFly) requireVolume(path)
    return SqliteMailboxState(path, externalCheckpoints = env["MAILBOX_SQLITE_EXTERNAL_CHECKPOINTS"]?.toBoolean() ?: false, clock = clock)
}

/**
 * For a database that can't be opened now, and so can't be told that it misses writes: without the
 * generation file it takes itself for a restored backup, and is checked against DynamoDB before it serves.
 */
private fun distrust(env: Map<String, String>) {
    val path = sqlitePath(env)
    runCatching { Files.deleteIfExists(path.resolveSibling("${path.fileName}${SqliteMailboxState.GENERATION_FILE_SUFFIX}")) }
        .onFailure { log.error("Delete the SQLite store before using it again: it misses writes, and can't be marked") }
}

/** DynamoDB no longer has the messages posted since SQLite took over alone: serving it would lose them. */
private fun requireDynamoUpToDate(store: SqliteMailboxState) =
    check(store.role != Role.ALONE) {
        "The SQLite store has replaced DynamoDB, which is out of date: refusing to use DynamoDB again. " +
            "To give up what only SQLite has, delete the database file first"
    }

private fun openDynamoOnly(
    env: Map<String, String>,
    clock: () -> Long,
): MailboxStore {
    // From here on a database left on the volume misses writes, which it must know if it's used again.
    if (Files.exists(sqlitePath(env))) {
        val leftover =
            runCatching { openSqlite(env, onFly = false, clock) }
                .onFailure {
                    log.error("Could not open the unused SQLite store: ${it::class.simpleName}")
                    distrust(env)
                }
                .getOrNull()
        leftover?.use {
            requireDynamoUpToDate(it)
            it.role = Role.STALE
        }
    }
    log.info("Using DynamoDB store")
    return openDynamoStore(env, clock)
}

/**
 * DynamoDB, with SQLite in shadow. Nobody depends on the shadow, so if it can't be opened or filled
 * the server runs without it. That is safe later too: it is checked against DynamoDB before it takes
 * over, as any shadow is ([distrust] if it was the primary before).
 */
private fun openShadowed(
    env: Map<String, String>,
    onFly: Boolean,
    clock: () -> Long,
    onStartFailure: (Throwable) -> Unit,
): MailboxStore {
    val sqlite =
        try {
            openSqlite(env, onFly, clock)
        } catch (e: Exception) {
            log.error("No SQLite shadow: ${e::class.simpleName}: ${e.message}")
            distrust(env)
            return openDynamoStore(env, clock)
        }
    try {
        requireDynamoUpToDate(sqlite)
        log.info("Using DynamoDB store, with SQLite in shadow")
        if (sqlite.initialized && sqlite.role != Role.STALE) {
            sqlite.role = Role.SHADOW
            return MirroredMailboxStore(openDynamoStore(env, clock), sqlite, serveSqlite = false)
        }
    } catch (e: Throwable) {
        sqlite.close()
        throw e
    }
    return StartingMailboxStore(
        open = {
            try {
                fill(env, sqlite, Role.SHADOW, clock)
                MirroredMailboxStore(openDynamoStore(env, clock), sqlite, serveSqlite = false)
            } catch (e: Exception) {
                sqlite.close()
                log.error("No SQLite shadow: ${e::class.simpleName}: ${e.message}")
                openDynamoStore(env, clock)
            }
        },
        onFailure = onStartFailure,
    )
}

private fun fill(
    env: Map<String, String>,
    sqlite: SqliteMailboxState,
    role: Role,
    clock: () -> Long,
) {
    dynamoClient(env).use { DynamoImport(it, sqlite, clock = clock).run() }
    sqlite.role = role
}

private fun openSqliteStore(
    env: Map<String, String>,
    onFly: Boolean,
    hasAws: Boolean,
    mirrored: Boolean,
    clock: () -> Long,
    onStartFailure: (Throwable) -> Unit,
): MailboxStore {
    val startEmpty = env["MAILBOX_SQLITE_START_EMPTY"]?.toBoolean() ?: false
    val role = if (mirrored) Role.PRIMARY else Role.ALONE
    val sqlite = openSqlite(env, onFly, clock)

    fun serving(): MailboxStore = if (mirrored) MirroredMailboxStore(openDynamoStore(env, clock), sqlite, serveSqlite = true) else sqlite
    try {
        if (mirrored) requireDynamoUpToDate(sqlite)
        log.info(if (mirrored) "Using SQLite store, mirrored to DynamoDB" else "Using SQLite store")
        // Its own writes, all of them: as PRIMARY or ALONE it has missed nothing.
        if (sqlite.initialized && sqlite.role in setOf(Role.PRIMARY, Role.ALONE)) {
            sqlite.role = role
            return serving()
        }
        if (!sqlite.initialized && !mirrored && (startEmpty || (!hasAws && !onFly))) {
            log.warn("Starting with an empty SQLite store")
            sqlite.markInitialized("empty")
            sqlite.role = role
            return serving()
        }
        check(hasAws) {
            "The SQLite store may lack messages, and there are no AWS credentials to check it against DynamoDB: " +
                "add them, or for a new store set MAILBOX_SQLITE_START_EMPTY=true to accept an empty one"
        }
        return StartingMailboxStore(
            open = {
                try {
                    fill(env, sqlite, role, clock)
                    serving()
                } catch (e: Throwable) {
                    sqlite.close()
                    throw e
                }
            },
            // Exit, so the machine restarts and the copy is tried again.
            onFailure = onStartFailure,
        )
    } catch (e: Throwable) {
        sqlite.close()
        throw e
    }
}

/** Without its volume mounted, the database would be on the machine's root disk, lost on every stop. */
private fun requireVolume(path: Path) {
    val dir = path.toAbsolutePath().parent
    check(Files.isDirectory(dir) && Files.getFileStore(dir) != Files.getFileStore(Path.of("/"))) {
        "$dir is not on a mounted volume; refusing to keep mailboxes on the machine's root disk"
    }
}
