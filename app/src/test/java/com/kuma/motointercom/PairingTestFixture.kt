package com.kuma.motointercom

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider

/** Owns the process-wide Room singleton for one Robolectric service fixture. */
internal class PairingTestFixture : AutoCloseable {
    private val instanceField = PairingDatabase::class.java.getDeclaredField("instance").apply {
        isAccessible = true
    }
    private val database: PairingDatabase

    init {
        check(instanceField.get(null) == null)
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Robolectric embeds the test and package names in the Windows path. Leave room
        // for SQLite journal/WAL sidecars while retaining Room's file-backed defaults.
        database = Room.databaseBuilder(context, PairingDatabase::class.java, "p.db").build()
        instanceField.set(null, database)
    }

    override fun close() {
        if (instanceField.get(null) === database) {
            instanceField.set(null, null)
        }
        database.close()
    }
}
