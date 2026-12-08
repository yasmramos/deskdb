package com.deskdb.core;

import com.deskdb.index.BTree;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A secondary index created through {@link DeskDB#createIndex} used to live
 * only in the catalog: the planner never saw it and inserts left it stale.
 * These tests pin the table-backed behaviour.
 */
class SecondaryIndexTest {

    private Path dbPath;
    private Path walPath;
    private DeskDB db;
    private Table users;

    @BeforeEach
    void setUp() throws Exception {
        dbPath = Files.createTempFile("deskdb_secondary_index", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
        db = DeskDB.open(dbPath);
        users = db.createTable("users",
                new Column("id", DataType.INT).primaryKey(),
                new Column("name", DataType.STRING),
                new Column("age", DataType.INT));
        db.table("users").insert()
                .value("id", 1).value("name", "Alice").value("age", 30).addRow()
                .value("id", 2).value("name", "Bob").value("age", 30).addRow()
                .value("id", 3).value("name", "Charlie").value("age", 40)
                .execute();
    }

    @AfterEach
    void tearDown() throws IOException {
        if (db != null) {
            db.close();
        }
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
    }

    private BTree<Integer, Long> index(String name) {
        return db.<Integer>getIndex("users", name);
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
    void createIndexIsRegisteredAndUsedByThePlanner() throws Exception {
        db.createIndex("users", "idx_age", "age");

        assertTrue(users.hasIndex("age"));
        assertNotNull(index("idx_age"));
        assertEquals(2, index("idx_age").search(30).size());

        List<Row> rows = db.table("users").select().where("age").is(30).execute();
        assertEquals(2, rows.size());
    }

    @Test
    void indexSeesRowsInsertedAfterCreation() throws Exception {
        db.createIndex("users", "idx_age", "age");

        db.table("users").insert()
                .value("id", 4).value("name", "Diana").value("age", 30)
                .execute();

        assertEquals(3, index("idx_age").search(30).size());
        assertEquals(3, db.table("users").select().where("age").is(30).execute().size());
    }

    @Test
    void updateMovesRowBetweenIndexEntries() throws Exception {
        db.createIndex("users", "idx_age", "age");
        long alice = rowIdOf(1);

        users.update(alice, Map.<String, Object>of("age", 50));

        assertEquals(1, index("idx_age").search(30).size());
        assertEquals(1, index("idx_age").search(50).size());
    }

    @Test
    void deleteRemovesRowFromIndex() throws Exception {
        db.createIndex("users", "idx_age", "age");
        long alice = rowIdOf(1);

        users.delete(alice);

        assertEquals(1, index("idx_age").search(30).size());
        assertEquals(1, db.table("users").select().where("age").is(30).execute().size());
    }

    @Test
    void reCreatingAnIndexOnTheSameColumnReplacesIt() throws Exception {
        db.createIndex("users", "idx_age", "age");
        db.createIndex("users", "idx_age_v2", "age");

        assertTrue(users.hasIndex("age"));
        assertNotNull(index("idx_age_v2"));
        assertEquals(2, index("idx_age_v2").search(30).size());
        assertNull(db.getIndex("users", "idx_age"));
    }

    @Test
    void rangeQueryOnNonUniqueIndexReturnsEveryRow() throws Exception {
        db.createIndex("users", "idx_age", "age");

        assertEquals(3, db.table("users").select().where("age").gt(29).execute().size());
        assertEquals(2, db.table("users").select().where("age").between(30, 30).execute().size());
    }
}
