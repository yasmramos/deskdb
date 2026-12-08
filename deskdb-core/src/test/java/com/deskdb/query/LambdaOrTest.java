package com.deskdb.query;

import com.deskdb.core.Column;
import com.deskdb.core.DataType;
import com.deskdb.core.DeskDB;
import com.deskdb.core.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The lambda WHERE API used to be AND-only. These tests cover OR on the same
 * and on different fields, plus SQL precedence (AND binds tighter than OR).
 */
class LambdaOrTest {

    private Path dbPath;
    private Path walPath;
    private DeskDB db;

    @BeforeEach
    void setUp() throws Exception {
        dbPath = Files.createTempFile("deskdb_lambda_or", ".deskdb");
        Files.deleteIfExists(dbPath);
        walPath = Paths.get(dbPath.toString() + ".wal");
        db = DeskDB.open(dbPath);
        db.createTable("users",
                new Column("id", DataType.INT).primaryKey(),
                new Column("name", DataType.STRING),
                new Column("age", DataType.INT),
                new Column("status", DataType.STRING));
        db.table("users").insert()
                .value("id", 1).value("name", "Alice").value("age", 25).value("status", "active").addRow()
                .value("id", 2).value("name", "Bob").value("age", 30).value("status", "active").addRow()
                .value("id", 3).value("name", "Charlie").value("age", 35).value("status", "inactive").addRow()
                .value("id", 4).value("name", "Diana").value("age", 28).value("status", "active").addRow()
                .value("id", 5).value("name", "Eve").value("age", 45).value("status", "inactive")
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

    private List<String> names(List<Row> rows) {
        return rows.stream().map(r -> (String) r.get("name")).sorted().collect(Collectors.toList());
    }

    @Test
    void orAcrossFields() throws Exception {
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("age").gt(40).or("status").eq("active").getValue())
                .execute();

        assertEquals(List.of("Alice", "Bob", "Diana", "Eve"), names(rows));
    }

    @Test
    void orOnSameField() throws Exception {
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("age").lt(26).or().gt(40).getValue())
                .execute();

        assertEquals(List.of("Alice", "Eve"), names(rows));
    }

    @Test
    void andBindsTighterThanOr() throws Exception {
        // age > 40 OR (status = active AND name = Alice) -> Alice, Eve
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("age").gt(40)
                        .or("status").eq("active")
                        .and("name").eq("Alice")
                        .getValue())
                .execute();

        assertEquals(List.of("Alice", "Eve"), names(rows));
    }

    @Test
    void mixedGroups() throws Exception {
        // age < 26 OR (status = inactive AND age > 30) -> Alice, Charlie, Eve
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("age").lt(26)
                        .or("status").eq("inactive")
                        .and("age").gt(30)
                        .getValue())
                .execute();

        assertEquals(List.of("Alice", "Charlie", "Eve"), names(rows));
    }
}
