package com.deskdb.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The {@code unique} flag used to be ignored. These tests pin the real
 * behaviour on the direct path, the fluent/transaction path and explicit
 * unique indexes.
 */
class UniqueConstraintTest {

    private Path dbPath;
    private Path walPath;
    private DeskDB db;
    private Table users;

    @BeforeEach
    void setUp() throws Exception {
        dbPath = Files.createTempFile("deskdb_unique", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
        db = DeskDB.open(dbPath);
        users = db.createTable("users",
                new Column("id", DataType.INT).primaryKey(),
                new Column("email", DataType.STRING).unique(),
                new Column("name", DataType.STRING));
    }

    @AfterEach
    void tearDown() throws IOException {
        if (db != null) {
            db.close();
        }
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
    }

    private long rowIdOf(int id) throws Exception {
        for (Row row : users.select(null)) {
            if (Integer.valueOf(id).equals(row.get("id"))) {
                return row.getRowId();
            }
        }
        throw new AssertionError("no row with id " + id);
    }

    @Test
    void directInsertRejectsDuplicate() throws Exception {
        users.insert(new Row(0, Map.<String, Object>of("id", 1, "email", "a@x")));

        assertThrows(UniqueConstraintViolationException.class,
                () -> users.insert(new Row(0, Map.<String, Object>of("id", 2, "email", "a@x"))));
        assertEquals(1, users.select(null).size());
    }

    @Test
    void fluentInsertRejectsDuplicate() throws Exception {
        db.table("users").insert().value("id", 1).value("email", "a@x").execute();

        assertThrows(UniqueConstraintViolationException.class, () ->
                db.table("users").insert().value("id", 2).value("email", "a@x").execute());
        assertEquals(1, users.select(null).size());
    }

    @Test
    void multipleNullsAreAllowed() throws Exception {
        db.table("users").insert().value("id", 1).value("name", "A").execute();
        db.table("users").insert().value("id", 2).value("name", "B").execute();

        assertEquals(2, users.select(null).size());
    }

    @Test
    void updateToExistingValueIsRejected() throws Exception {
        db.table("users").insert()
                .value("id", 1).value("email", "a@x").addRow()
                .value("id", 2).value("email", "b@x")
                .execute();
        long row2 = rowIdOf(2);

        assertThrows(UniqueConstraintViolationException.class,
                () -> users.update(row2, Map.<String, Object>of("email", "a@x")));
    }

    @Test
    void updateKeepingOwnValueIsAllowed() throws Exception {
        db.table("users").insert().value("id", 1).value("email", "a@x").execute();
        long row1 = rowIdOf(1);

        users.update(row1, Map.<String, Object>of("name", "Alice"));

        assertEquals("Alice", users.select(null).get(0).get("name"));
    }

    @Test
    void deleteThenReinsertSameValueIsAllowed() throws Exception {
        db.table("users").insert().value("id", 1).value("email", "a@x").execute();
        long row1 = rowIdOf(1);

        users.delete(row1);
        db.table("users").insert().value("id", 2).value("email", "a@x").execute();

        assertEquals(1, users.select(null).size());
    }

    @Test
    void createUniqueIndexValidatesExistingRows() throws Exception {
        db.createTable("plain",
                new Column("id", DataType.INT).primaryKey(),
                new Column("code", DataType.STRING));
        db.table("plain").insert()
                .value("id", 1).value("code", "x").addRow()
                .value("id", 2).value("code", "x")
                .execute();

        assertThrows(UniqueConstraintViolationException.class,
                () -> db.createIndex("plain", "idx_code", "code", true));

        // A non-unique index is fine on duplicate data.
        db.createIndex("plain", "idx_code", "code", false);
    }

    @Test
    void uniqueIndexRejectsLaterDuplicates() throws Exception {
        db.createTable("plain",
                new Column("id", DataType.INT).primaryKey(),
                new Column("code", DataType.STRING));
        db.table("plain").insert().value("id", 1).value("code", "x").execute();
        db.createIndex("plain", "idx_code", "code", true);

        assertThrows(UniqueConstraintViolationException.class, () ->
                db.table("plain").insert().value("id", 2).value("code", "x").execute());
    }

    @Test
    void failedCommitAppliesNothing() throws Exception {
        Transaction tx = db.beginTransaction();
        try {
            db.table("users", tx).insert().value("id", 1).value("email", "a@x").execute();
            db.table("users", tx).insert().value("id", 2).value("email", "a@x").execute();

            assertThrows(UniqueConstraintViolationException.class, tx::commit);
        } finally {
            tx.close();
        }

        assertEquals(0, users.select(null).size());
    }
}
