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
 * LIKE, IN and NULL predicates in the lambda WHERE API.
 */
class LambdaPredicateTest {

    private Path dbPath;
    private Path walPath;
    private DeskDB db;

    @BeforeEach
    void setUp() throws Exception {
        dbPath = Files.createTempFile("deskdb_lambda_pred", ".deskdb");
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
                .value("id", 5).value("name", "Eve").value("age", 45).value("status", null)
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
    void likePrefix() throws Exception {
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("name").like("A%").getValue())
                .execute();

        assertEquals(List.of("Alice"), names(rows));
    }

    @Test
    void likeSuffixAndSingleChar() throws Exception {
        assertEquals(List.of("Alice", "Charlie", "Eve"),
                names(db.table("users").select().where(u -> u.field("name").like("%e").getValue()).execute()));
        assertEquals(List.of("Bob"),
                names(db.table("users").select().where(u -> u.field("name").like("B_b").getValue()).execute()));
    }

    @Test
    void inVarargs() throws Exception {
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("age").in(25, 45).getValue())
                .execute();

        assertEquals(List.of("Alice", "Eve"), names(rows));
    }

    @Test
    void inCollection() throws Exception {
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("name").in(List.of("Bob", "Diana")).getValue())
                .execute();

        assertEquals(List.of("Bob", "Diana"), names(rows));
    }

    @Test
    void isNullAndIsNotNull() throws Exception {
        assertEquals(List.of("Eve"),
                names(db.table("users").select().where(u -> u.field("status").isNull().getValue()).execute()));
        assertEquals(List.of("Alice", "Bob", "Charlie", "Diana"),
                names(db.table("users").select().where(u -> u.field("status").isNotNull().getValue()).execute()));
    }

    @Test
    void combinesWithOr() throws Exception {
        List<Row> rows = db.table("users").select()
                .where(u -> u.field("name").like("A%").or("age").in(40, 45).getValue())
                .execute();

        assertEquals(List.of("Alice", "Eve"), names(rows));
    }
}
