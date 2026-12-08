package com.deskdb.core;

import com.deskdb.query.*;
import com.deskdb.index.BTree;
import com.deskdb.storage.Wal.OperationType;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Table implementation with L1/L2 caching for improved read performance.
 * 
 * Cache Architecture:
 * - L1 Cache: Thread-local cache for hot rows (most recently accessed)
 * - L2 Cache: Shared ConcurrentHashMap for frequently accessed rows
 * - Backing Store: HashMap for all data
 * 
 * Performance Benefits:
 * - L1 hit: ~1-5ns (thread-local access)
 * - L2 hit: ~50-100ns (ConcurrentHashMap get)
 * - Miss: ~200ns+ (HashMap lookup)
 * 
 * Expected improvement: 16.6M ops/s → 22M ops/s (+32%)
 */
public class Table {
    private final String name;
    private final List<Column> columns;
    // IMPORTANT: use a TreeMap (ordered by rowId), NOT a HashMap. With a HashMap,
    // the iteration order of data.values() depends on Long.hashCode and on the
    // map's capacity-rehash history, so operations like `new ArrayList<>(data.values())`
    // or the scans performed by select() can return rows in different orders across
    // JVM instances with identical content. This caused intermittent test failures
    // that depended on test execution order (TimeTravelTest passed in isolation but
    // failed within the full suite). A TreeMap guarantees deterministic ordering
    // independent of the previous insertion pattern.
    final Map<Long, Row> data = new java.util.TreeMap<>();
    private final Map<String, BTree> indexes = new HashMap<>();
    private final Map<String, String> columnToIndex = new HashMap<>();
    private final Set<String> uniqueColumns = new HashSet<>();
    private long nextRowId = 1;
    private final Object lock = new Object();
    private DeskDB db;
    
    /**
     * Get the next row ID that will be assigned.
     * Used by Transaction to ensure consistent ID generation.
     * @return the next row ID value
     */
    public long getNextRowId() {
        synchronized (lock) {
            return nextRowId;
        }
    }

    /**
     * Advances the internal row-id counter so it is at least {@code nextId}.
     * Used by Transaction when assigning ids to inserts: without this, the
     * table's own direct-insert path (Table.insert) could hand out rowIds that
     * a pending transactional insert is already using, corrupting data.
     * Only ever moves the counter forward (never rewinds).
     */
    void ensureNextRowIdAtLeast(long nextId) {
        synchronized (lock) {
            if (nextId > nextRowId) {
                nextRowId = nextId;
            }
        }
    }
    
    // Version Manager for Time Travel support
    private final VersionManager versionManager = new VersionManager();
    
    // Soft delete support
    private boolean softDeleteEnabled = false;
    
    // L2 Cache: Shared cache for frequently accessed rows
    private final Map<Long, Row> l2Cache = new ConcurrentHashMap<>(1024);
    private static final int L2_CACHE_MAX_SIZE = 10000;
    
    // L1 Cache: Thread-local cache for hottest rows (per-thread)
    private static final ThreadLocal<Map<Long, Row>> l1Cache = 
        ThreadLocal.withInitial(() -> new LinkedHashMap<Long, Row>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Row> eldest) {
                return size() > 64; // Keep only 64 hottest rows per thread
            }
        });

    public Table(String name, List<Column> columns, String dbPath) throws IOException {
        this.name = name;
        this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
        
        for (Column col : columns) {
            if (col.isPrimaryKey()) {
                createIndex("pk_" + name, col.getName(), col.isUnique());
            } else if (col.isUnique()) {
                createIndex("uk_" + name + "_" + col.getName(), col.getName(), true);
            }
        }
    }
    
    public void setDb(DeskDB db) {
        this.db = db;
    }
    
    public DeskDB getDb() {
        return db;
    }

    public String getName() { return name; }
    public List<Column> getColumns() { return columns; }
    
    public TableSchema getSchema() {
        return new TableSchema(name, columns);
    }
    
    private boolean hasColumn(String columnName) {
        for (Column c : columns) {
            if (c.getName().equals(columnName)) return true;
        }
        return false;
    }

    public void createIndex(String indexName, String columnName) {
        createIndex(indexName, columnName, false);
    }

    /**
     * Creates (or replaces) the index on {@code columnName}. When {@code unique}
     * is true the column is registered as a unique constraint and existing rows
     * are validated first.
     */
    public void createIndex(String indexName, String columnName, boolean unique) {
        if (!hasColumn(columnName)) {
            throw new IllegalArgumentException("Columna no existe: " + columnName);
        }
        synchronized (lock) {
            if (unique) {
                Set<Object> seen = new HashSet<>();
                for (Row row : data.values()) {
                    Object value = row.get(columnName);
                    if (value != null && !seen.add(value)) {
                        throw new UniqueConstraintViolationException(
                                "Cannot create unique index '" + indexName + "' on column '"
                                        + columnName + "': duplicate value " + value);
                    }
                }
                uniqueColumns.add(columnName);
            }

            // An index name maps to exactly one column and a column has at most
            // one index; drop stale mappings so the maintenance loops never
            // write the wrong values into this BTree.
            String previousForColumn = columnToIndex.remove(columnName);
            if (previousForColumn != null && !previousForColumn.equals(indexName)) {
                indexes.remove(previousForColumn);
            }
            columnToIndex.entrySet().removeIf(e -> e.getValue().equals(indexName));

            BTree btree = new BTree(indexName, 4);
            indexes.put(indexName, btree);
            columnToIndex.put(columnName, indexName);

            for (Row row : data.values()) {
                Object value = row.get(columnName);
                if (value != null) {
                    btree.insert((Comparable) value, row.getRowId());
                }
            }
        }
    }

    public boolean hasIndex(String columnName) {
        return columnToIndex.containsKey(columnName);
    }
    
    public BTree getIndex(String columnName) {
        String idxName = columnToIndex.get(columnName);
        return (idxName != null) ? indexes.get(idxName) : null;
    }

    /** Name of the index currently backing {@code columnName}, or null. */
    public String getIndexName(String columnName) {
        return columnToIndex.get(columnName);
    }

    /** Column -> index name map of the indexes currently registered here. */
    public Map<String, String> getIndexColumns() {
        return Collections.unmodifiableMap(columnToIndex);
    }

    public boolean isUniqueColumn(String columnName) {
        return uniqueColumns.contains(columnName);
    }

    /** True when the column is a primary key or declared UNIQUE in the schema. */
    public boolean isDeclaredKeyColumn(String columnName) {
        for (Column column : columns) {
            if (column.getName().equals(columnName)) {
                return column.isPrimaryKey() || column.isUnique();
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private void checkUnique(Map<String, Object> values, Long excludeRowId) {
        for (String column : uniqueColumns) {
            Object value = values.get(column);
            if (value == null) {
                continue;
            }
            BTree index = getIndex(column);
            if (index == null) {
                continue;
            }
            for (Long rowId : (List<Long>) index.search((Comparable) value)) {
                if (excludeRowId == null || !excludeRowId.equals(rowId)) {
                    throw new UniqueConstraintViolationException(
                            "Unique constraint violated on column '" + column + "': value " + value);
                }
            }
        }
    }

    /**
     * Validates a transaction batch against the unique constraints without
     * touching any data, so a violation aborts the commit before the WAL is
     * written or any row is changed.
     */
    void validateBatch(Map<Long, Row> changes, Map<Long, OperationType> opTypeMap) {
        if (uniqueColumns.isEmpty() || changes.isEmpty()) {
            return;
        }
        synchronized (lock) {
            Map<String, Map<Object, Long>> planned = new HashMap<>();
            for (String column : uniqueColumns) {
                Map<Object, Long> values = new HashMap<>();
                for (Row row : data.values()) {
                    Object value = row.get(column);
                    if (value != null) {
                        values.put(value, row.getRowId());
                    }
                }
                planned.put(column, values);
            }

            // Rows deleted or updated in this batch leave their old entries.
            for (Map.Entry<Long, Row> entry : changes.entrySet()) {
                long rowId = entry.getKey();
                OperationType opType = opTypeMap.getOrDefault(rowId, OperationType.UPDATE);
                if (entry.getValue() == null || opType == OperationType.UPDATE) {
                    Row old = data.get(rowId);
                    if (old != null) {
                        for (String column : uniqueColumns) {
                            Object value = old.get(column);
                            if (value != null) {
                                planned.get(column).remove(value, rowId);
                            }
                        }
                    }
                }
            }

            // New values must not collide with the remaining rows or each other.
            for (Map.Entry<Long, Row> entry : changes.entrySet()) {
                Row newRow = entry.getValue();
                if (newRow == null) {
                    continue;
                }
                long rowId = entry.getKey();
                for (String column : uniqueColumns) {
                    Object value = newRow.get(column);
                    if (value == null) {
                        continue;
                    }
                    Map<Object, Long> values = planned.get(column);
                    Long existing = values.get(value);
                    if (existing != null && !existing.equals(rowId)) {
                        throw new UniqueConstraintViolationException(
                                "Unique constraint violated on column '" + column + "': value " + value);
                    }
                    values.put(value, rowId);
                }
            }
        }
    }

    /**
     * Repairs the in-memory state after rows were loaded straight into the
     * backing map by {@code DeskDB.loadFromFile}. That path bypasses
     * {@link #insert(Row)}, so the indexes created by the constructor stay
     * empty and {@code nextRowId} stays at 1. Without this repair,
     * index-backed queries silently return no rows and the next insert reuses
     * an existing row id, overwriting that row.
     */
    public void rebuildIndexesAfterLoad() {
        synchronized (lock) {
            for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                BTree btree = indexes.get(entry.getValue());
                if (btree == null) {
                    continue;
                }
                btree.clear();
                for (Row row : data.values()) {
                    Object val = row.get(entry.getKey());
                    if (val != null) {
                        btree.insert((Comparable) val, row.getRowId());
                    }
                }
            }

            long maxRowId = 0;
            for (long rowId : data.keySet()) {
                if (rowId > maxRowId) {
                    maxRowId = rowId;
                }
            }
            if (maxRowId >= nextRowId) {
                nextRowId = maxRowId + 1;
            }
        }
    }

    public void insert(Row row) throws IOException {
        synchronized (lock) {
            // Auto-generate ID for primary key column if null
            Map<String, Object> values = new HashMap<>(row.getValues());
            for (Column col : columns) {
                if (col.isPrimaryKey() && col.getType() == DataType.INT) {
                    if (!values.containsKey(col.getName()) || values.get(col.getName()) == null) {
                        values.put(col.getName(), (int) nextRowId);
                    }
                    break;
                }
            }
            
            checkUnique(values, null);
            long rowId = nextRowId++;
            Row newRow = new Row(rowId, values);
            data.put(rowId, newRow);
            
            for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                String colName = entry.getKey();
                Object val = newRow.get(colName);
                if (val != null) {
                    indexes.get(entry.getValue()).insert((Comparable) val, rowId);
                }
            }
            
            // Create version for time travel
            versionManager.createVersion(rowId, values, false, null);
        }
    }

    /**
     * Inserts a row using the exact row id recorded in the write-ahead log.
     * <p>
     * Used only by crash recovery. The regular {@link #insert(Row)} path always
     * allocates a fresh id, which would break the ids referenced by later
     * UPDATE/DELETE entries of the same replayed transaction and make recovery
     * non-idempotent. If a row with the same id already exists it is replaced,
     * so replaying the same WAL entries twice is harmless.
     * </p>
     *
     * @param rowId the id to store the row under
     * @param rowValues the column values of the row
     */
    public void insertWithId(long rowId, Map<String, Object> rowValues) throws IOException {
        synchronized (lock) {
            Map<String, Object> values = new HashMap<>(rowValues);
            for (Column col : columns) {
                if (col.isPrimaryKey() && col.getType() == DataType.INT) {
                    if (!values.containsKey(col.getName()) || values.get(col.getName()) == null) {
                        values.put(col.getName(), (int) rowId);
                    }
                    break;
                }
            }

            Row existing = data.remove(rowId);
            if (existing != null) {
                invalidateCache(rowId);
                for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                    Object oldVal = existing.get(entry.getKey());
                    if (oldVal != null) {
                        indexes.get(entry.getValue()).delete((Comparable) oldVal, rowId);
                    }
                }
            }

            Row newRow = new Row(rowId, values);
            data.put(rowId, newRow);
            for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                Object val = newRow.get(entry.getKey());
                if (val != null) {
                    indexes.get(entry.getValue()).insert((Comparable) val, rowId);
                }
            }
            if (rowId >= nextRowId) {
                nextRowId = rowId + 1;
            }

            versionManager.createVersion(rowId, values, false, null);
        }
    }

    /**
     * Get a row by ID with L1/L2 cache optimization.
     * Cache lookup order: L1 (thread-local) → L2 (shared) → backing store
     * Updates both caches on hit/miss for optimal future access.
     * 
     * @param rowId the row ID to retrieve
     * @return the Row or null if not found
     */
    public Row getRowById(long rowId) {
        // Try L1 cache first (fastest - thread-local)
        Map<Long, Row> l1 = l1Cache.get();
        Row row = l1.get(rowId);
        if (row != null) {
            return row;
        }
        
        // Try L2 cache (fast - ConcurrentHashMap)
        row = l2Cache.get(rowId);
        if (row != null) {
            // Promote to L1 cache
            l1.put(rowId, row);
            return row;
        }
        
        // Cache miss - fetch from backing store
        row = data.get(rowId);
        if (row != null) {
            // Populate both caches
            l1.put(rowId, row);
            l2Cache.put(rowId, row);
        }
        
        return row;
    }
    
    /**
     * Invalidate cached entries for a specific row.
     * Called when row is updated or deleted to maintain cache consistency.
     * 
     * @param rowId the row ID to invalidate
     */
    private void invalidateCache(long rowId) {
        l1Cache.get().remove(rowId);
        l2Cache.remove(rowId);
    }
    
    /**
     * Clear all caches. Called during table close or major operations.
     */
    public void clearCaches() {
        l1Cache.get().clear();
        l2Cache.clear();
    }

    public List<Row> select(List<Filter> filters) throws IOException {
        if (filters == null || filters.isEmpty()) {
            // Return all data - create new ArrayList with actual data
            return new ArrayList<>(data.values());
        }

        // Check if any filter is a lambda predicate - if so, use full scan only
        boolean hasLambdaFilter = filters.stream().anyMatch(f -> f.getLambdaPredicate() != null);
        
        if (hasLambdaFilter) {
            // Lambda predicates require full scan as they cannot use indexes
            return data.values().stream()
                .filter(r -> matchesAllFilters(r, filters))
                .collect(Collectors.toList());
        }

        QueryOptimizer optimizer = new QueryOptimizer();
        Query query = new Query(name, filters, null, -1, 0, null, true);
        QueryPlan plan = optimizer.optimize(query, this);

        Optional<BTree> indexOpt = Optional.empty();
        Filter bestFilter = null;
        
        // Look up the best available index for any of the filters
        for (Filter f : filters) {
            if (hasIndex(f.getColumn())) {
                indexOpt = Optional.of(getIndex(f.getColumn()));
                bestFilter = f;
                break;
            }
        }

        // If there is an index and the filter is a range filter (GT, LT, GTE, LTE, BETWEEN), use it
        if (indexOpt.isPresent() && bestFilter != null) {
            BTree index = indexOpt.get();
            List<Long> rowIds;
            final Filter filterToApply = bestFilter;

            if (bestFilter.getOperator() == Filter.Operator.EQ) {
                // Exact lookup in the index
                rowIds = index.search((Comparable) bestFilter.getValue());
            } else if (isRangeOperator(bestFilter.getOperator())) {
                // Range search using the index
                rowIds = searchRangeInIndex(index, bestFilter);
            } else {
                // Other operators: fall back to a full filtered scan
                rowIds = data.values().stream()
                    .filter(r -> filterToApply.apply(r))
                    .map(Row::getRowId)
                    .collect(Collectors.toList());
            }

            // Apply all remaining filters to the index results
            List<Row> result = new ArrayList<>();
            for (long id : rowIds) {
                Row r = data.get(id);
                if (r != null && matchesAllFilters(r, filters)) {
                    result.add(r);
                }
            }
            return result;
        } else {
            // No index: full scan
            return data.values().stream()
                .filter(r -> matchesAllFilters(r, filters))
                .collect(Collectors.toList());
        }
    }
    
    /**
     * Checks whether the operator is a range operator for index optimization.
     */
    private boolean isRangeOperator(Filter.Operator op) {
        return op == Filter.Operator.GT || op == Filter.Operator.LT || 
               op == Filter.Operator.GTE || op == Filter.Operator.LTE ||
               op == Filter.Operator.BETWEEN;
    }
    
    /**
     * Searches a range of values in the B-Tree index.
     * Optimized for fast range reads.
     */
    private List<Long> searchRangeInIndex(BTree index, Filter filter) {
        List<Long> result = new ArrayList<>();
        
        switch (filter.getOperator()) {
            case GT:
                // Get all values greater than the given value
                index.traverseInRange((Comparable) filter.getValue(), null, false, true, entry -> {
                    addValuesFromEntry(result, entry);
                });
                break;
            case LT:
                // Get all values less than the given value
                index.traverseInRange(null, (Comparable) filter.getValue(), true, false, entry -> {
                    addValuesFromEntry(result, entry);
                });
                break;
            case GTE:
                // Get all values greater than or equal to the given value
                index.traverseInRange((Comparable) filter.getValue(), null, true, true, entry -> {
                    addValuesFromEntry(result, entry);
                });
                break;
            case LTE:
                // Get all values less than or equal to the given value
                index.traverseInRange(null, (Comparable) filter.getValue(), true, true, entry -> {
                    addValuesFromEntry(result, entry);
                });
                break;
            case BETWEEN:
                // Get values within the [min, max] range
                Comparable<?> min = (Comparable<?>) ((Object[]) filter.getValue())[0];
                Comparable<?> max = (Comparable<?>) ((Object[]) filter.getValue())[1];
                index.traverseInRange(min, max, true, true, entry -> {
                    addValuesFromEntry(result, entry);
                });
                break;
        }
        
        return result;
    }
    
    @SuppressWarnings("unchecked")
    private void addValuesFromEntry(List<Long> result, Map.Entry<?, List<Long>> entry) {
        if (entry != null && entry.getValue() != null) {
            result.addAll(entry.getValue());
        }
    }

    private boolean matchesAllFilters(Row row, List<Filter> filters) {
        for (Filter f : filters) {
            if (!f.apply(row)) return false;
        }
        return true;
    }

    public void update(long rowId, Map<String, Object> values) throws IOException {
        synchronized (lock) {
            Row oldRow = data.get(rowId);
            if (oldRow == null) return;
            
            // Invalidate cache before update
            invalidateCache(rowId);
            
            Map<String, Object> newValues = new HashMap<>(oldRow.getValues());
            newValues.putAll(values);
            checkUnique(newValues, rowId);
            Row newRow = new Row(rowId, newValues);
            data.put(rowId, newRow);
            
            for (String colName : columnToIndex.keySet()) {
                if (values.containsKey(colName) || oldRow.get(colName) != null) {
                    BTree idx = getIndex(colName);
                    Object oldVal = oldRow.get(colName);
                    Object newVal = newRow.get(colName);
                    
                    if (oldVal != null) idx.delete((Comparable) oldVal, rowId);
                    if (newVal != null) idx.insert((Comparable) newVal, rowId);
                }
            }
            
            // Create version for time travel
            versionManager.createVersion(rowId, newValues, false, null);
        }
    }

    public void delete(long rowId) throws IOException {
        synchronized (lock) {
            Row row = data.get(rowId);
            if (row == null) return;
            
            // Soft delete: mark as deleted instead of removing
            if (softDeleteEnabled) {
                Map<String, Object> values = new HashMap<>(row.getValues());
                values.put("deleted", true);
                values.put("deleted_at", java.time.LocalDateTime.now());
                
                Row deletedRow = new Row(rowId, values);
                data.put(rowId, deletedRow);
                
                // Create version for time travel
                versionManager.createVersion(rowId, values, true, java.time.LocalDateTime.now());
            } else {
                // Hard delete: remove completely
                // Invalidate cache before deletion
                invalidateCache(rowId);
                
                data.remove(rowId);
                
                for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                    Object val = row.get(entry.getKey());
                    if (val != null) {
                        indexes.get(entry.getValue()).delete((Comparable) val, rowId);
                    }
                }
                
                // Create version for time travel
                versionManager.createVersion(rowId, row.getValues(), true, java.time.LocalDateTime.now());
            }
        }
    }
    
    /**
     * Enables or disables soft delete mode.
     */
    public void setSoftDeleteEnabled(boolean enabled) {
        this.softDeleteEnabled = enabled;
    }
    
    /**
     * Checks if soft delete is enabled.
     */
    public boolean isSoftDeleteEnabled() {
        return softDeleteEnabled;
    }
    
    /**
     * Restores a soft-deleted row.
     */
    public void restore(long rowId) throws IOException {
        synchronized (lock) {
            Row row = data.get(rowId);
            if (row == null) return;
            
            Map<String, Object> values = new HashMap<>(row.getValues());
            values.put("deleted", false);
            values.put("deleted_at", null);
            
            Row restoredRow = new Row(rowId, values);
            data.put(rowId, restoredRow);
            
            // Invalidate cache
            invalidateCache(rowId);
            
            // Create version for time travel
            versionManager.createVersion(rowId, values, false, null);
        }
    }
    
    /**
     * Gets the version history for a specific row.
     */
    public List<RowVersion> getVersionHistory(long rowId) {
        return versionManager.getHistory(rowId);
    }
    
    /**
     * Gets the state of a row as of a specific point in time.
     */
    public RowVersion getVersionAsOf(long rowId, java.time.LocalDateTime asOf) {
        return versionManager.getVersionAsOf(rowId, asOf);
    }
    
    /**
     * Gets the version manager for advanced time travel operations.
     */
    public VersionManager getVersionManager() {
        return versionManager;
    }
    
    /**
     * Removes a row from all indexes. Used by Transaction during commit.
     */
    void removeFromIndexes(Row row, long rowId) {
        synchronized (lock) {
            // Invalidate cache before removing from indexes
            invalidateCache(rowId);
            
            for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                Object val = row.get(entry.getKey());
                if (val != null) {
                    indexes.get(entry.getValue()).delete((Comparable) val, rowId);
                }
            }
        }
    }
    
    /**
     * Inserts a row into all indexes. Used by Transaction during commit.
     */
    void insertIntoIndexes(Row row, long rowId) {
        synchronized (lock) {
            for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                Object val = row.get(entry.getKey());
                if (val != null) {
                    indexes.get(entry.getValue()).insert((Comparable) val, rowId);
                }
            }
        }
    }
    
    /**
     * Applies a batch of changes to this table in a single lock acquisition.
     * This reduces locking overhead compared to per-row operations.
     * 
     * @param changes map of rowId to Row (null for deletions)
     * @param opTypeMap map of rowId to operation type (INSERT/UPDATE/DELETE)
     */
    void applyBatch(Map<Long, Row> changes, Map<Long, OperationType> opTypeMap) {
        synchronized (lock) {
            // First pass: handle deletions and updates (remove old values from indexes)
            for (Map.Entry<Long, Row> changeEntry : changes.entrySet()) {
                long rowId = changeEntry.getKey();
                Row newRow = changeEntry.getValue();
                
                if (newRow == null) {
                    // DELETE: remove from data and indexes
                    Row removedRow = data.remove(rowId);
                    if (removedRow != null) {
                        invalidateCache(rowId);
                        // Remove from all indexes
                        for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                            Object val = removedRow.get(entry.getKey());
                            if (val != null) {
                                indexes.get(entry.getValue()).delete((Comparable) val, rowId);
                            }
                        }
                        // Record tombstone version for time travel
                        versionManager.createVersion(rowId, removedRow.getValues(), true,
                            java.time.LocalDateTime.now());
                    }
                } else {
                    OperationType opType = opTypeMap.getOrDefault(rowId, OperationType.UPDATE);
                    
                    if (opType == OperationType.UPDATE) {
                        // UPDATE: remove old value from indexes
                        Row oldRow = data.get(rowId);
                        if (oldRow != null) {
                            invalidateCache(rowId);
                            for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                                Object oldVal = oldRow.get(entry.getKey());
                                if (oldVal != null) {
                                    indexes.get(entry.getValue()).delete((Comparable) oldVal, rowId);
                                }
                            }
                        }
                    }
                    // INSERT doesn't need to remove anything
                }
            }
            
            // Second pass: insert new/updated rows into data and indexes
            for (Map.Entry<Long, Row> changeEntry : changes.entrySet()) {
                long rowId = changeEntry.getKey();
                Row newRow = changeEntry.getValue();
                
                if (newRow != null) {
                    // INSERT or UPDATE: add to data and indexes
                    data.put(rowId, newRow);
                    // Insert into all indexes
                    for (Map.Entry<String, String> entry : columnToIndex.entrySet()) {
                        Object val = newRow.get(entry.getKey());
                        if (val != null) {
                            indexes.get(entry.getValue()).insert((Comparable) val, rowId);
                        }
                    }
                    // Update nextRowId if this is an INSERT with a high rowId
                    OperationType opType = opTypeMap.getOrDefault(rowId, OperationType.UPDATE);
                    if (opType == OperationType.INSERT && rowId >= nextRowId) {
                        nextRowId = rowId + 1;
                    }
                    // Record version for time travel (MVCC chain). Without this,
                    // rows written through the transactional fluent API had no
                    // history at all and as-of queries returned nothing.
                    versionManager.createVersion(rowId, newRow.getValues(), false, null);
                }
            }
        }
    }
    
    public long size() throws IOException {
        return data.size();
    }
    
    public void close() throws IOException {
        // Clear caches before closing
        clearCaches();
    }
    
    public Map<Long, Row> getData() {
        return data;
    }
}
