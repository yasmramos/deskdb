package com.deskdb.core;

import com.deskdb.query.InsertBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An INT primary key left null is auto-generated, matching the behaviour of the
 * direct {@link Table#insert(Row)} path. This must also hold for inserts made
 * through transactions / the {@link InsertBuilder}, and must continue from the
 * right value after a database is reopened.
 */
class AutoIncrementTest {

    private Path dbPath;
    private Path walPath;

    @BeforeEach
    void setUp() throws IOException {
        dbPath = Files.createTempFile("deskdb_autoincrement", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
    }

    private void createItems(DeskDB db) throws IOException {
        db.createTable("items",
                new Column("id", DataType.INT).primaryKey(),
                new Column("name", DataType.STRING));
    }

    private List<Integer> sortedIds(DeskDB db) throws Exception {
        List<Integer> ids = new ArrayList<>();
        for (Row row : db.table("items").select().execute()) {
            Integer id = (Integer) row.get("id");
            assertNotNull(id, "auto-generated primary key must not be null");
            ids.add(id);
        }
        Collections.sort(ids);
        return ids;
    }

    @Test
    void insertWithoutIntPrimaryKeyGeneratesSequentialIds() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createItems(db);
            for (int i = 0; i < 3; i++) {
                db.table("items").insert().value("name", "I" + i).execute();
            }

            assertEquals(List.of(1, 2, 3), sortedIds(db));
        }
    }

    @Test
    void batchInsertGeneratesUniqueIds() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createItems(db);

            InsertBuilder builder = db.table("items").insert();
            for (int i = 0; i < 5; i++) {
                builder.value("name", "B" + i).addRow();
            }
            builder.execute();

            assertEquals(List.of(1, 2, 3, 4, 5), sortedIds(db));
        }
    }

    @Test
    void autoIncrementContinuesAfterReopen() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createItems(db);
            for (int i = 0; i < 3; i++) {
                db.table("items").insert().value("name", "I" + i).execute();
            }
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            db.table("items").insert().value("name", "I3").execute();

            assertEquals(List.of(1, 2, 3, 4), sortedIds(db));
        }
    }

    @Test
    void explicitIntPrimaryKeyIsPreserved() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createItems(db);
            db.table("items").insert().value("id", 42).value("name", "explicit").execute();
            db.table("items").insert().value("name", "auto").execute();

            List<Row> rows = db.table("items").select().execute();
            assertEquals(2, rows.size());

            Set<Integer> ids = new HashSet<>();
            for (Row row : rows) {
                Integer id = (Integer) row.get("id");
                assertNotNull(id, "primary key must not be null");
                assertTrue(ids.add(id), "primary keys must be unique");
            }
            assertTrue(ids.contains(42), "explicit primary key must be preserved");
        }
    }
}
