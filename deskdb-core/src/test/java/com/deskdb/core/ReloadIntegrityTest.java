package com.deskdb.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for state that must be reconstructed when a database file is
 * reopened: rows are loaded directly into the backing map, bypassing the normal
 * insert path, so indexes and the row-id counter must be repaired explicitly.
 */
class ReloadIntegrityTest {

    private Path dbPath;
    private Path walPath;

    @BeforeEach
    void setUp() throws IOException {
        dbPath = Files.createTempFile("deskdb_reload", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
    }

    private void createUsers(DeskDB db) throws IOException {
        db.createTable("users",
                new Column("id", DataType.LONG).primaryKey(),
                new Column("name", DataType.STRING),
                new Column("age", DataType.INT));
    }

    private void insertUsers(DeskDB db, int count) throws Exception {
        for (long i = 1; i <= count; i++) {
            db.table("users")
                    .insert()
                    .value("id", i)
                    .value("name", "U" + i)
                    .value("age", (int) i)
                    .execute();
        }
    }

    @Test
    void indexedEqualityLookupWorksAfterReopen() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsers(db);
            insertUsers(db, 5);
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            List<Row> byId = db.table("users").select().where("id").is(3L).execute();
            assertEquals(1, byId.size(), "primary-key lookup must use a rebuilt index");
            assertEquals("U3", byId.get(0).get("name"));
        }
    }

    @Test
    void indexedRangeLookupWorksAfterReopen() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsers(db);
            insertUsers(db, 5);
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            assertEquals(4, db.table("users").select().where("id").greaterThan(1L).execute().size());
            assertEquals(3, db.table("users").select().where("id").between(2L, 4L).execute().size());
        }
    }

    @Test
    void insertAfterReopenDoesNotOverwriteExistingRows() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsers(db);
            insertUsers(db, 3);
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            db.table("users").insert().value("id", 4L).value("name", "U4").value("age", 4).execute();

            List<Row> all = db.table("users").select().execute();
            assertEquals(4, all.size(), "insert after reopen must add a row, not overwrite one");

            Set<Long> primaryKeys = new TreeSet<>();
            Set<Long> rowIds = new HashSet<>();
            for (Row row : all) {
                primaryKeys.add((Long) row.get("id"));
                assertTrue(rowIds.add(row.getRowId()), "internal row id reused after reopen");
            }
            assertEquals(new TreeSet<>(Set.of(1L, 2L, 3L, 4L)), primaryKeys);
        }
    }
}
