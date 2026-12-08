package com.deskdb.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Secondary index definitions used to be session-scoped. They are now stored
 * in the .deskdb file (format v2) and re-created when the database is opened.
 */
class IndexPersistenceTest {

    private Path dbPath;
    private Path walPath;

    @BeforeEach
    void setUp() throws IOException {
        dbPath = Files.createTempFile("deskdb_index_persist", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
    }

    private DeskDB createWithData() throws Exception {
        DeskDB db = DeskDB.open(dbPath);
        db.createTable("users",
                new Column("id", DataType.INT).primaryKey(),
                new Column("name", DataType.STRING),
                new Column("age", DataType.INT));
        db.table("users").insert()
                .value("id", 1).value("name", "Alice").value("age", 30).addRow()
                .value("id", 2).value("name", "Bob").value("age", 30).addRow()
                .value("id", 3).value("name", "Charlie").value("age", 40)
                .execute();
        db.createIndex("users", "idx_age", "age");
        db.createIndex("users", "idx_name", "name", true);
        return db;
    }

    @Test
    void secondaryIndexSurvivesReopen() throws Exception {
        createWithData().close();

        try (DeskDB db = DeskDB.open(dbPath)) {
            Table users = db.getTable("users");
            assertTrue(users.hasIndex("age"));
            assertNotNull(db.getIndex("users", "idx_age"));
            assertEquals(2, db.<Integer>getIndex("users", "idx_age").search(30).size());
            assertEquals(2, db.table("users").select().where("age").is(30).execute().size());
        }
    }

    @Test
    void uniqueIndexSurvivesReopenAndStillRejectsDuplicates() throws Exception {
        createWithData().close();

        try (DeskDB db = DeskDB.open(dbPath)) {
            Table users = db.getTable("users");
            assertTrue(users.isUniqueColumn("name"));
            assertNotNull(db.getIndex("users", "idx_name"));
            assertThrows(UniqueConstraintViolationException.class, () ->
                    db.table("users").insert()
                            .value("id", 4).value("name", "Alice").value("age", 50)
                            .execute());
        }
    }

    @Test
    void reopeningAndSavingAgainKeepsIndexes() throws Exception {
        createWithData().close();

        try (DeskDB db = DeskDB.open(dbPath)) {
            db.saveToFile();
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            assertNotNull(db.getIndex("users", "idx_age"));
            assertTrue(db.getTable("users").isUniqueColumn("name"));
        }
    }

    @Test
    void dataStillLoadsWhenThereAreNoIndexes() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            db.createTable("plain",
                    new Column("id", DataType.INT).primaryKey(),
                    new Column("value", DataType.STRING));
            db.table("plain").insert().value("id", 1).value("value", "x").execute();
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            assertEquals(1, db.getTable("plain").select(null).size());
        }
    }
}
