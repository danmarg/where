package net.af0.where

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
 * For `sqlite` (docs/sqlite-mailbox-store.md):
 * - `MAILBOX_SQLITE_PATH`: the database file, default [DEFAULT_SQLITE_PATH].
 * - `MAILBOX_SQLITE_EXTERNAL_CHECKPOINTS=true`: Litestream runs alongside and owns checkpointing.
 * - AWS credentials: a database that has never been filled is first filled from DynamoDB.
 * - `MAILBOX_SQLITE_START_EMPTY=true`: start a new database empty instead. Required on Fly when
 *   there are no AWS credentials, so a lost volume or a forgotten secret can't pass unnoticed.
 */
internal fun openMailboxStore(
    env: Map<String, String>,
    onStartFailure: (Throwable) -> Unit = { exitProcess(1) },
): MailboxStore {
    val onFly = env["FLY_APP_NAME"] != null
    val hasAws = env["AWS_ACCESS_KEY_ID"] != null
    return when (val kind = env["MAILBOX_STORE"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }) {
        "sqlite" -> openSqliteStore(env, onFly, hasAws, onStartFailure)
        "dynamo" -> openDynamoStore(env)
        null -> if (hasAws) openDynamoStore(env) else openInMemoryStore(onFly)
        "memory" -> openInMemoryStore(onFly)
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
    )

private fun openDynamoStore(env: Map<String, String>): MailboxStore {
    log.info("Using DynamoDB store")
    return DynamoMailboxState(
        dynamoClient(env),
        compactPayloads = env["MAILBOX_COMPACT_PAYLOADS"]?.toBoolean() ?: false,
        maxReadUnits = parseThroughputUnits("MAILBOX_MAX_READ_UNITS", env["MAILBOX_MAX_READ_UNITS"]),
        maxWriteUnits = parseThroughputUnits("MAILBOX_MAX_WRITE_UNITS", env["MAILBOX_MAX_WRITE_UNITS"]),
    )
}

private fun openSqliteStore(
    env: Map<String, String>,
    onFly: Boolean,
    hasAws: Boolean,
    onStartFailure: (Throwable) -> Unit,
): MailboxStore {
    val path = Path.of(env["MAILBOX_SQLITE_PATH"]?.takeIf { it.isNotBlank() } ?: DEFAULT_SQLITE_PATH)
    val startEmpty = env["MAILBOX_SQLITE_START_EMPTY"]?.toBoolean() ?: false
    if (onFly) requireVolume(path)
    log.info("Using SQLite store")
    val store = SqliteMailboxState(path, externalCheckpoints = env["MAILBOX_SQLITE_EXTERNAL_CHECKPOINTS"]?.toBoolean() ?: false)
    try {
        if (store.initialized) return store
        if (startEmpty || !hasAws) {
            check(startEmpty || !onFly) {
                "The SQLite store is new and there is no DynamoDB to fill it from: restore a backup, " +
                    "or set MAILBOX_SQLITE_START_EMPTY=true to accept an empty one"
            }
            log.warn("Starting with an empty SQLite store")
            store.markInitialized("empty")
            return store
        }
        val client = dynamoClient(env)
        return StartingMailboxStore(
            open = {
                try {
                    client.use { DynamoImport(it, store).run() }
                    store
                } catch (e: Throwable) {
                    store.close()
                    throw e
                }
            },
            // Exit, so the machine restarts and the import starts over (see DynamoImport).
            onFailure = onStartFailure,
        )
    } catch (e: Throwable) {
        store.close()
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
