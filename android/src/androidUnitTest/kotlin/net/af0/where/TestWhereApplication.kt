package net.af0.where

import android.content.Context
import android.content.SharedPreferences
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import kotlinx.coroutines.Dispatchers
import net.af0.where.db.WhereDatabase
import net.af0.where.e2ee.E2eeManager
import net.af0.where.e2ee.RawKeyValueStorage
import net.af0.where.e2ee.UserStore

private fun createTestSqlDriver(
    context: android.content.Context,
    name: String? = null,
): SqlDriver {
    return AndroidSqliteDriver(
        WhereDatabase.Schema,
        context,
        name,
    )
}

/** In-memory RawKeyValueStorage for unit tests (Android Keystore is unavailable in Robolectric). */
private class InMemoryRawKeyValueStorage : RawKeyValueStorage {
    private val data = mutableMapOf<String, String>()

    override fun getString(key: String): String? = data[key]

    override fun putString(
        key: String,
        value: String,
    ) {
        data[key] = value
    }
}

class TestWhereApplication : WhereApplication() {
    private val inMemoryStorage = InMemoryRawKeyValueStorage()

    override val encryptedPrefs: SharedPreferences by lazy {
        getSharedPreferences("test_encrypted_prefs", Context.MODE_PRIVATE)
    }

    // Not UnconfinedTestDispatcher(): creating one reads Dispatchers.Main, and the app's storage
    // warm-up thread creates this while a test's setup may be inside Dispatchers.setMain.
    override val e2eeManager: E2eeManager by lazy { E2eeManager(createTestSqlDriver(this), Dispatchers.Unconfined) }

    /**
     * UserStore still uses in-memory storage here because it stores simple global settings
     * and doesn't require the complex transactional safety or WAL that E2eeManager needs.
     * In-memory is sufficient for unit testing the higher-level logic.
     */
    override val userStore: UserStore by lazy { UserStore(inMemoryStorage) }

    private val realFriendPoller by lazy { FriendPoller(locationClient, e2eeManager, userStore, locationSource, uiStateStore) }

    /** Tests can swap the poller to observe what [LocationServiceRestartWorker] does. */
    internal var friendPollerOverride: FriendPoller? = null

    override val friendPoller: FriendPoller get() = friendPollerOverride ?: realFriendPoller
}
