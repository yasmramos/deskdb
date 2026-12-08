package com.deskdb.query;

import com.deskdb.core.Column;
import com.deskdb.core.DataType;
import com.deskdb.core.DeskDB;
import com.deskdb.core.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code ignoreDuplicates()} used to be a no-op: duplicates were always
 * inserted. These tests pin the real semantics.
 */
class IgnoreDuplicatesTest {

    private Path dbPath;
    private Path walPath;
    private DeskDB db;

    @BeforeEach
    void setUp() throws IOException {
        dbPath = Files.createTempFile("deskdb_dup", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
        db = DeskDB.open(dbPath);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (db != null) {
            db.close();
        }
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
    }

    private void createUsers() throws IOException {
        db.createTable("users",
                new Column("id", DataType.INT).primaryKey(),
                new Column("email", DataType.STRING).unique(),
                new Column("name", DataType.STRING));
    }

    private int countUsers() throws Exception {
        return db.table("users").select().execute().size();
    }

    @Test
    void skipsDuplicateOnExplicitColumn() throws Exception {
        createUsers();
        db.table("users").insert()
                .value("id", 1).value("email", "a@x").value("name", "A")
                .execute();

        db.table("users").insert()
                .value("id", 2).value("email", "a@x").value("name", "A2")
                .ignoreDuplicates().onDuplicateKey("email")
                .execute();

        assertEquals(1, countUsers());
    }

    @Test
    void skipsDuplicatesWithinBatch() throws Exception {
        createUsers();
        db.table("users").insert()
                .value("id", 1).value("email", "a@x").value("name", "A").addRow()
                .value("id", 2).value("email", "a@x").value("name", "A2").addRow()
                .value("id", 3).value("email", "b@x").value("name", "B")
                .ignoreDuplicates().onDuplicateKey("email")
                .execute();

        assertEquals(2, countUsers());
    }

    @Test
    void usesPrimaryKeyAndUniqueColumnsByDefault() throws Exception {
        createUsers();
        db.table("users").insert()
                .value("id", 1).value("email", "a@x").value("name", "A")
                .execute();

        // No onDuplicateKey(): email is unique, so it must be used.
        db.table("users").insert()
                .value("id", 2).value("email", "a@x").value("name", "A2")
                .ignoreDuplicates()
                .execute();

        assertEquals(1, countUsers());
    }

    @Test
    void nullKeysNeverConflict() throws Exception {
        createUsers();
        db.table("users").insert()
                .value("id", 1).value("name", "A")
                .execute();

        db.table("users").insert()
                .value("id", 2).value("name", "B")
                .ignoreDuplicates().onDuplicateKey("email")
                .execute();

        assertEquals(2, countUsers());
    }

    @Test
    void transactionSeesPendingInserts() throws Exception {
        createUsers();
        try (Transaction tx = db.beginTransaction()) {
            db.table("users", tx).insert()
                    .value("id", 1).value("email", "a@x").value("name", "A")
                    .ignoreDuplicates().onDuplicateKey("email")
                    .execute();
            db.table("users", tx).insert()
                    .value("id", 2).value("email", "a@x").value("name", "A2")
                    .ignoreDuplicates().onDuplicateKey("email")
                    .execute();
            tx.commit();
        }

        assertEquals(1, countUsers());
    }
}
