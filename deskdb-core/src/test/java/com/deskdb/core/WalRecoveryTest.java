package com.deskdb.core;

import com.deskdb.storage.Wal;
import com.deskdb.storage.Wal.OperationType;
import com.deskdb.util.Serializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Crash-recovery tests for the write-ahead log.
 *
 * <p>These exercise the path where committed transactions live only in the WAL
 * (because the process died before close()/checkpoint) and must be replayed
 * into the tables loaded from the .deskdb file.</p>
 */
public class WalRecoveryTest {

    private Path dbPath;
    private Path walPath;

    @BeforeEach
    public void setUp() throws IOException {
        dbPath = Files.createTempFile("deskdb_recovery_", ".deskdb");
        walPath = Paths.get(dbPath.toString() + ".wal");
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
    }

    @AfterEach
    public void tearDown() throws IOException {
        Files.deleteIfExists(dbPath);
        Files.deleteIfExists(walPath);
        Files.deleteIfExists(Paths.get(dbPath.toString() + ".tmp"));
        if (Files.isDirectory(dbPath.getParent())) {
            try (java.util.stream.Stream<Path> files = Files.list(dbPath.getParent())) {
                files.filter(p -> p.getFileName().toString()
                                .startsWith(dbPath.getFileName().toString() + ".wal.corrupt-"))
                        .forEach(p -> {
                            try {
                                Files.deleteIfExists(p);
                            } catch (IOException ignored) {
                            }
                        });
            }
        }
    }

    private void createUsersTable(DeskDB db) throws IOException {
        db.createTable("users",
                new Column("id", DataType.LONG).primaryKey(),
                new Column("name", DataType.STRING));
    }

    private Map<String, Object> row(long id, String name) {
        Map<String, Object> values = new HashMap<>();
        values.put("id", id);
        values.put("name", name);
        return values;
    }

    private void appendInsert(Wal wal, long txId, String table, long rowId, Map<String, Object> values) throws IOException {
        wal.write(txId, OperationType.INSERT, table, String.valueOf(rowId), Serializer.serialize(values));
    }

    private void appendUpdate(Wal wal, long txId, String table, long rowId, Map<String, Object> values) throws IOException {
        wal.write(txId, OperationType.UPDATE, table, String.valueOf(rowId), Serializer.serialize(values));
    }

    private void appendDelete(Wal wal, long txId, String table, long rowId) throws IOException {
        wal.write(txId, OperationType.DELETE, table, String.valueOf(rowId), new byte[0]);
    }

    @Test
    public void recoveryPreservesRowIdsAndReplaysInTransactionOrder() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsersTable(db);
        }

        // Simulate a crash that left these committed operations in the WAL only.
        try (Wal wal = Wal.open(walPath)) {
            // tx 10: insert row 7 then update it. The update must see the insert.
            appendInsert(wal, 10, "users", 7, row(7, "Ana"));
            appendUpdate(wal, 10, "users", 7, row(7, "Ana Updated"));
            wal.writeCommit(10, true);

            // tx 11: insert row 8.
            appendInsert(wal, 11, "users", 8, row(8, "Beto"));
            wal.writeCommit(11, true);

            // tx 12: rolled back, must not be replayed.
            appendInsert(wal, 12, "users", 9, row(9, "RolledBack"));
            wal.writeRollback(12);
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            Map<Long, Row> data = db.getTable("users").getData();

            assertEquals(2, data.size(), "only committed transactions should be replayed");
            assertNotNull(data.get(7L), "row id must be preserved by recovery");
            assertEquals("Ana Updated", data.get(7L).get("name"));
            assertNotNull(data.get(8L));
            assertEquals("Beto", data.get(8L).get("name"));
            assertNull(data.get(9L), "rolled-back insert must be discarded");

            // Recovery must checkpoint the replayed state and truncate the WAL so
            // the same transactions are not applied again on the next startup.
            assertTrue(Wal.recover(walPath).isEmpty(), "WAL should be truncated after recovery");
        }
    }

    @Test
    public void crashBeforeCloseRecoversCommittedInserts() throws Exception {
        DeskDB db = DeskDB.open(dbPath);
        createUsersTable(db);

        try (Transaction tx = db.beginTransaction()) {
            tx.table("users").insert().value("id", 5L).value("name", "Crash").execute();
            tx.commit();
        }

        // Make the WAL durable, then close only the WAL channel to emulate an
        // abrupt process death: the main .deskdb file is never saved.
        db.getWal().flush();
        db.getWal().close();
        // Intentionally no db.close() here.

        try (DeskDB reopened = DeskDB.open(dbPath)) {
            List<Row> rows = reopened.table("users").select().execute();
            assertEquals(1, rows.size(), "committed insert must survive a crash before close");
            assertEquals(5L, rows.get(0).get("id"));
            assertEquals("Crash", rows.get(0).get("name"));
        }
    }

    @Test
    public void recoveryToleratesEntriesForMissingTables() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsersTable(db);
        }

        try (Wal wal = Wal.open(walPath)) {
            // A table that no longer exists must not abort the whole replay.
            appendInsert(wal, 20, "ghost", 1, row(1, "nobody"));
            wal.writeCommit(20, true);

            appendInsert(wal, 21, "users", 1, row(1, "Survivor"));
            wal.writeCommit(21, true);
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            Map<Long, Row> data = db.getTable("users").getData();
            assertEquals(1, data.size());
            assertEquals("Survivor", data.get(1L).get("name"));
        }
    }

    @Test
    public void replayingTheSameEntriesTwiceIsIdempotent() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsersTable(db);
        }

        try (DeskDB db = DeskDB.open(dbPath)) {
            // Write committed entries through this instance's own WAL.
            Wal wal = db.getWal();
            appendInsert(wal, 30, "users", 7, row(7, "Once"));
            wal.writeCommit(30, true);
            wal.flush();

            Transaction.recover(db, walPath);
            Transaction.recover(db, walPath);

            Map<Long, Row> data = db.getTable("users").getData();
            assertEquals(1, data.size(), "replaying the same WAL twice must not duplicate rows");
            assertEquals("Once", data.get(7L).get("name"));
        }
    }

    @Test
    public void safeWriteConcernCommitCompletesWithoutStalling() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsersTable(db);
            db.setWriteConcern(WriteConcern.SAFE);

            try (Transaction tx = db.beginTransaction()) {
                tx.table("users").insert().value("id", 1L).value("name", "Safe").execute();
                tx.commit();
            }

            assertEquals(1, db.table("users").select().execute().size());
        }
    }

    @Test
    public void walHeaderSurvivesAppendsAndReopen() throws Exception {
        // Regression: a new WAL used to write its first entries at offset 0,
        // overwriting the magic bytes and making the file unreadable.
        try (Wal wal = Wal.open(walPath)) {
            appendInsert(wal, 1, "users", 1, row(1, "A"));
            wal.writeCommit(1, true);
        }

        try (Wal reopened = Wal.open(walPath)) {
            assertEquals(2, reopened.readAll().size(), "header must stay intact after appends");
        }
    }

    @Test
    public void corruptWalIsQuarantinedInsteadOfBlockingOpen() throws Exception {
        try (DeskDB db = DeskDB.open(dbPath)) {
            createUsersTable(db);
        }

        Files.write(walPath, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});

        try (DeskDB db = DeskDB.open(dbPath)) {
            // The valid main file must still open and keep its schema.
            assertNotNull(db.getTable("users"));
        }

        try (java.util.stream.Stream<Path> files = Files.list(dbPath.getParent())) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString()
                            .startsWith(dbPath.getFileName().toString() + ".wal.corrupt-")),
                    "corrupt WAL should be preserved for inspection");
        }
    }
}
