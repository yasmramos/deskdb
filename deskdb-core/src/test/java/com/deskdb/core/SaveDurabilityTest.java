package com.deskdb.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the atomic + durable save path: the temp file is fully written and
 * fsynced, then renamed over the database, and no leftover temp file remains.
 */
class SaveDurabilityTest {

    private Path dbPath;
    private Path walPath;
    private Path tmpPath;

    @BeforeEach
    void setUp() throws IOException {
        dbPath = Files.createTempFile("deskdb_durable", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
        tmpPath = Paths.get(dbPath.toString() + ".tmp");
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
        Files.deleteIfExists(tmpPath);
    }

    @Test
    void saveToFileIsCompleteAndLeavesNoTempFile() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            db.createTable("users",
                    new Column("id", DataType.LONG).primaryKey(),
                    new Column("name", DataType.STRING));
            for (long i = 1; i <= 50; i++) {
                db.table("users").insert().value("id", i).value("name", "U" + i).execute();
            }

            db.saveToFile();

            assertTrue(Files.exists(dbPath), "database file must exist after save");
            assertTrue(Files.size(dbPath) > 0, "database file must not be empty");
            assertFalse(Files.exists(tmpPath), "temp file must be renamed away");
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            assertEquals(50, db.table("users").select().execute().size());
        }
    }
}
