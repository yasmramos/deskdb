package com.deskdb.core;

import com.deskdb.index.BTree;
import com.deskdb.mapping.ObjectStore;
import com.deskdb.storage.Wal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Main entry point for DeskDB.
 * Manages database opening/closing and provides access to tables.
 * Acts as a Facade delegating to CatalogManager for metadata operations.
 * All content is saved in a single .deskdb file (like H2).
 */
public class DeskDB implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(DeskDB.class);

    // ==================== FORMATO EN DISCO (.deskdb v1) ====================
    // Cabecera de formato: magic (4 bytes ASCII "DESK") + version (2 bytes).
    // Sin cabecera se asume formato legacy v0 (solo lectura de compatibilidad).
    static final int MAGIC = 0x4445534B; // "DESK"
    static final short FORMAT_VERSION = 2;
    static final short MIN_FORMAT_VERSION = 1;

    // Códigos de tipo EXPLÍCITOS y estables por contrato. NO usar ordinal() del enum:
    // reordenar o insertar constantes en DataType rompería todas las BD existentes.
    // Estos valores son parte del formato .deskdb v1 y nunca deben cambiar de número.
    static final byte T_NULL = -1;
    static final byte T_STRING = 1;
    static final byte T_INT = 2;
    static final byte T_LONG = 3;
    static final byte T_DOUBLE = 4;
    static final byte T_DECIMAL = 5;
    static final byte T_BOOLEAN = 6;
    static final byte T_DATE = 7;
    static final byte T_TIMESTAMP = 8;   // millis (long) + nanos (int)
    static final byte T_BLOB = 9;
    static final byte T_JSON = 10;
    
    // ThreadLocal para rastrear transacciones activas y evitar anidamiento
    private static final ThreadLocal<Transaction> currentTransaction = new ThreadLocal<>();

    private final Path dbPath;
    private final CatalogManager catalogManager; // Delegated metadata management
    private final ObjectStore objectStore; // Single shared instance for object persistence
    private Wal wal;
    private WriteConcern writeConcern = WriteConcern.NORMAL; // Default write concern
    private boolean closed = false;
    private final AtomicInteger transactionCounter = new AtomicInteger(0);
    private final ReentrantReadWriteLock dbLock = new ReentrantReadWriteLock();
    private final boolean inMemoryOnly; // Flag to indicate if this is an in-memory only database

    public String getFilePath() {
        return dbPath.toString();
    }

    private DeskDB(Path dbPath) throws IOException {
        this.dbPath = dbPath;
        this.catalogManager = new CatalogManager(); // Initialize catalog manager
        this.inMemoryOnly = false;
        
        // Determinar ruta del WAL (mismo directorio que el archivo .deskdb)
        Path walPath = dbPath.resolveSibling(dbPath.getFileName().toString() + ".wal");
        
        // Initialize WAL FIRST before recovery to avoid NPE. A corrupt or
        // unreadable WAL must not block opening an otherwise valid database:
        // quarantine it for inspection and continue with a fresh WAL, since an
        // unparseable WAL cannot be replayed anyway.
        try {
            this.wal = Wal.open(walPath);
        } catch (IOException walError) {
            Path quarantine = walPath.resolveSibling(
                    walPath.getFileName().toString() + ".corrupt-" + System.currentTimeMillis());
            logger.error("WAL at {} is unreadable ({}); moving it to {} and starting a fresh WAL",
                    walPath.toAbsolutePath(), walError.getMessage(), quarantine.getFileName());
            try {
                Files.move(walPath, quarantine, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveError) {
                Files.deleteIfExists(walPath);
            }
            this.wal = Wal.open(walPath);
        }
        
        if (Files.exists(dbPath)) {
            try {
                loadFromFile();
            } catch (IOException e) {
                logger.error("Error loading existing data from {}: {}", dbPath.toAbsolutePath(), e.getMessage());
                // Close WAL and rethrow to prevent opening a corrupted database
                if (wal != null) {
                    try { wal.close(); } catch (Exception ignore) {}
                }
                throw new IOException("Failed to load database from '" + dbPath.toAbsolutePath() + 
                        "'. The file may be corrupted or is not a valid DeskDB file.", e);
            }
        } else {
            // Crear directorio padre si no existe
            if (dbPath.getParent() != null) {
                Files.createDirectories(dbPath.getParent());
            }
            // No guardar inmediatamente, el primer checkpoint o close lo hará
            // Esto evita errores cuando dbPath es un directorio temporal
        }

        // Replay committed-but-not-checkpointed transactions from the WAL.
        // This runs even when the .deskdb file is absent: the schema is now
        // persisted on createTable, so the tables needed to replay into are
        // available, and committed data survives a crash before the first
        // checkpoint.
        if (Files.exists(walPath)) {
            try {
                int applied = Transaction.recover(this, walPath);
                if (applied > 0) {
                    checkpointAfterRecovery();
                }
            } catch (Exception e) {
                logger.warn("Recovery failed: {}", e.getMessage());
            }
        }
        
        // Initialize ObjectStore AFTER loading data to ensure proper order
        this.objectStore = new ObjectStore(this, false);
        this.objectStore.initialize();  // Explicit initialization after data load
        
        logger.info("DeskDB opened at {} with WAL at {}", dbPath.toAbsolutePath(), walPath.toAbsolutePath());
    }
    
    /**
     * Creates an in-memory only DeskDB instance.
     * All data (both SQL tables and objects) will be lost when the instance is closed or the JVM exits.
     * This is useful for testing or temporary data storage.
     * 
     * <p><strong>Performance Note:</strong> This implementation creates NO temporary files on the filesystem.
     * All data structures reside purely in RAM using ConcurrentHashMaps and HashMaps. This avoids:
     * <ul>
     *   <li>File I/O overhead for read/write operations</li>
     *   <li>Memory leaks from deleteOnExit() hooks in the JVM</li>
     *   <li>Disk space consumption for temporary data</li>
     * </ul>
     * </p>
     *
     * @return In-memory DeskDB instance
     * @throws IOException if there is an IO error (should never happen for in-memory mode)
     */
    public static DeskDB inMemory() throws IOException {
        // Use a symbolic path - no actual file operations occur when inMemoryOnly=true
        Path virtualPath = java.nio.file.Paths.get("memory://deskdb_" + System.nanoTime());
        
        DeskDB db = new DeskDB(virtualPath, true);
        logger.info("In-memory DeskDB created (zero disk I/O, pure RAM storage)");
        return db;
    }
    
    /**
     * Private constructor for in-memory mode.
     * Initializes all components without any filesystem interaction.
     * 
     * @param dbPath Virtual path (used only for identification, no file operations)
     * @param inMemoryOnly Flag to disable all persistence operations
     * @throws IOException if initialization fails
     */
    private DeskDB(Path dbPath, boolean inMemoryOnly) throws IOException {
        this.dbPath = dbPath;
        this.catalogManager = new CatalogManager();
        this.inMemoryOnly = inMemoryOnly;
        // Initialize ObjectStore with in-memory flag - no WAL or disk persistence
        this.objectStore = new ObjectStore(this, true);
        this.wal = null; // Explicitly null - no Write-Ahead Log for in-memory mode
        
        logger.info("In-memory DeskDB initialized (zero filesystem dependencies)");
    }

    /**
     * Abre una base de datos DeskDB en la ruta especificada.
     * Si el archivo no existe, se crea uno nuevo.
     *
     * @param path Ruta al archivo .deskdb
     * @return Instancia de DeskDB
     * @throws IOException si hay un error de E/S
     */
    public static DeskDB open(String path) throws IOException {
        return open(Path.of(path));
    }

    /**
     * Abre una base de datos DeskDB en la ruta especificada.
     *
     * @param path Ruta al archivo .deskdb o directorio (si es directorio, se usará db.deskdb dentro)
     * @return Instancia de DeskDB
     * @throws IOException si hay un error de E/S
     */
    public static DeskDB open(Path path) throws IOException {
        // Handle case where path is a directory - convert to file path inside that directory
        if (Files.isDirectory(path)) {
            Path newPath = path.resolve("db.deskdb");
            logger.info("Path '{}' is a directory, using database file at '{}'", path.toAbsolutePath(), newPath.toAbsolutePath());
            path = newPath;
        }
        
        if (!path.toString().endsWith(".deskdb")) {
            logger.warn("La ruta no termina en .deskdb, pero se procederá");
        }
        
        File parentDir = path.getParent() != null ? path.getParent().toFile() : new File(".");
        if (!parentDir.exists()) {
            Files.createDirectories(path.getParent() != null ? path.getParent() : Path.of("."));
        }
        
        return new DeskDB(path);
    }

    /**
     * Obtiene una tabla por nombre para realizar operaciones.
     * Si existe una transacción activa en este hilo, la utiliza automáticamente.
     *
     * @param tableName Nombre de la tabla
     * @return TableOperations para realizar CRUD
     */
    public TableOperations table(String tableName) {
        checkClosed();
        // Reutilizar transacción activa si existe
        Transaction existingTx = currentTransaction.get();
        if (existingTx != null) {
            return new TableOperations(this, tableName, existingTx);
        }
        return new TableOperations(this, tableName);
    }

    /**
     * Obtiene una tabla por nombre para realizar operaciones dentro de una transacción.
     */
    public TableOperations table(String tableName, Transaction transaction) {
        checkClosed();
        return new TableOperations(this, tableName, transaction);
    }

    /**
     * Crea una tabla con el esquema especificado.
     *
     * @param tableName Nombre de la tabla
     * @param columns Columnas de la tabla
     * @return Table para operar con la tabla creada
     * @throws IOException si hay un error al crear la tabla
     */
    public Table createTable(String tableName, Column... columns) throws IOException {
        checkClosed();
        
        // Use write lock to ensure thread-safe table creation
        dbLock.writeLock().lock();
        try {
            if (catalogManager.hasTable(tableName)) {
                throw new IllegalStateException("La tabla '" + tableName + "' ya existe");
            }
            
            TableSchema schema = new TableSchema(tableName, List.of(columns));
            catalogManager.registerSchema(schema);
            
            Table table = new Table(tableName, List.of(columns), dbPath.toString());
            table.setDb(this);
            catalogManager.registerTable(table);
            catalogManager.registerIndex(tableName, new java.util.concurrent.ConcurrentHashMap<>());
            
            // Crear índice automático para primary key
            for (Column col : columns) {
                if (col.isPrimaryKey()) {
                    createIndex(tableName, col.getName() + "_idx", col.getName());
                }
            }
            
            // Persist the schema immediately. Without this, a crash between the
            // first commit and the first close()/checkpoint leaves a WAL with
            // data but no table definitions to replay it into, silently losing
            // committed transactions. Writing the (empty) schema is cheap and
            // makes committed WAL entries recoverable on the next startup.
            if (!inMemoryOnly) {
                saveToFile();
            }

            logger.info("Tabla '{}' creada con {} columnas", tableName, columns.length);
            return table;
        } finally {
            dbLock.writeLock().unlock();
        }
    }

    /**
     * Obtiene una tabla existente por nombre.
     *
     * @param tableName Nombre de la tabla
     * @return Table existente
     * @throws IllegalStateException si la tabla no existe
     */
    public Table getTable(String tableName) {
        checkClosed();
        Table table = catalogManager.getTable(tableName);
        if (table == null) {
            throw new IllegalStateException("La tabla '" + tableName + "' no existe");
        }
        return table;
    }

    /**
     * Looks up a table without throwing when it is absent.
     * Recovery uses this because a WAL may reference tables that no longer
     * exist; a single missing table must not abort the whole replay.
     */
    Table getTableOrNull(String tableName) {
        return catalogManager.getTable(tableName);
    }

    /**
     * Cierra la base de datos y persiste los datos en disco.
     *
     * @throws IOException si hay un error al guardar
     */
    public void close() throws IOException {
        if (!closed) {
            // Defensive cleanup: remove any transaction still bound to this
            // thread's ThreadLocal so it does not leak into other DeskDB
            // instances or tests running on the same thread. Transactions
            // opened on *other* threads are the responsibility of those
            // threads (they are rolled back on close()/GC of the tx itself).
            Transaction tx = currentTransaction.get();
            if (tx != null && tx.getDb() == this) {
                currentTransaction.remove();
            }

            // Always persist when there is something to save (schema or data),
            // even if the file does not exist yet: a brand-new database with
            // created tables and zero rows must persist its schema on close.
            if (!inMemoryOnly && hasContentToSave()) {
                saveToFile();
            }
            
            // Close and truncate WAL since data is now persisted
            if (wal != null) {
                wal.close();
                // Truncate WAL file after successful persistence
                try {
                    java.nio.file.Files.deleteIfExists(wal.getWalPath());
                } catch (Exception e) {
                    logger.warn("Could not delete WAL file: {}", e.getMessage());
                }
            }
            closed = true;
            logger.info("DeskDB closed at {}", dbPath.toAbsolutePath());
        }
    }
    
    /**
     * Persists the state reconstructed by WAL recovery and then truncates the
     * WAL. Order matters: the main file must be durable before the WAL entries
     * are discarded, otherwise a crash in between would lose the replayed data.
     * Replaying the same entries again is also safe because recovery now
     * preserves row ids, making every replayed operation idempotent.
     */
    private void checkpointAfterRecovery() throws IOException {
        if (inMemoryOnly || wal == null) {
            return;
        }
        if (hasContentToSave()) {
            saveToFile();
        }
        wal.truncate();
    }

    /**
     * Obtiene el WAL de la base de datos.
     * <p><strong>Nota:</strong> en modo in-memory no existe WAL y este método
     * devuelve {@code null}. Los llamadores deben comprobar null antes de usarlo,
     * o consultar {@link #hasWal()}.</p>
     * @return El WAL instance, o null en modo in-memory
     */
    public Wal getWal() {
        return wal;
    }

    /**
     * Indica si esta instancia tiene WAL disponible (false en modo in-memory).
     */
    public boolean hasWal() {
        return wal != null;
    }

    /**
     * Inicia una nueva transacción ACID.
     * Si ya existe una transacción activa en este hilo, la devuelve (evita anidamiento).
     * 
     * @return Transacción para realizar operaciones atómicas
     */
    public Transaction beginTransaction() throws IOException {
        return beginTransaction(false);
    }
    
    /**
     * Starts a new transaction with explicit commit/rollback control.
     * 
     * @param autoCommit if true, changes are committed automatically (implicit transaction)
     *                   if false, user must explicitly call commit() or rollback()
     * @return Transaction for performing atomic operations
     * @throws IOException if database is closed
     */
    public Transaction beginTransaction(boolean autoCommit) throws IOException {
        checkClosed();
        
        // Nota de semántica: aquí autoCommit=true significa "transacción implícita
        // de un solo uso" (auto-commitea al cerrar). El ThreadLocal currentTransaction
        // SOLO almacena transacciones explícitas (autoCommit=false), por lo que la
        // antigua comprobación de reutilización en la rama autoCommit era código
        // muerto (siempre devolvía null) y se ha eliminado.
        Transaction tx = new Transaction(this, !autoCommit, writeConcern);
        if (!autoCommit) {
            currentTransaction.set(tx);
        }
        logger.debug("Started new transaction {} in thread {} (autoCommit={})", 
            transactionCounter.incrementAndGet(), Thread.currentThread().getName(), autoCommit);
        return tx;
    }
    
    /**
     * Sets the write concern level for durability vs performance trade-off.
     * 
     * @param writeConcern The write concern level (ASYNC, NORMAL, or SAFE)
     */
    public void setWriteConcern(WriteConcern writeConcern) {
        this.writeConcern = writeConcern;
        logger.info("Write concern set to {}", writeConcern);
    }
    
    /**
     * Gets the current write concern level.
     * 
     * @return The current write concern level
     */
    public WriteConcern getWriteConcern() {
        return writeConcern;
    }
    
    /**
     * Obtiene la transacción activa actual en este hilo, si existe.
     * @return La transacción activa o null si no hay ninguna
     */
    public Transaction getCurrentTransaction() {
        return currentTransaction.get();
    }
    
    /**
     * Libera la transacción activa del hilo actual (llamado internamente tras commit/rollback).
     */
    void releaseCurrentTransaction() {
        currentTransaction.remove();
    }

    /**
     * Verifica si la base de datos está cerrada.
     */
    public boolean isClosed() {
        return closed;
    }

    /**
     * Obtiene el esquema de una tabla.
     */
    TableSchema getSchema(String tableName) {
        return catalogManager.getSchema(tableName);
    }

    /**
     * Registra un esquema de tabla.
     */
    void registerSchema(String tableName, TableSchema schema) {
        catalogManager.registerSchema(schema);
    }

    /**
     * Gets all tables from the catalog manager.
     * @return Map of table names to tables
     */
    Map<String, Table> getTables() {
        // For backward compatibility with saveToFile and other internal methods
        Map<String, Table> result = new java.util.HashMap<>();
        for (Table table : catalogManager.getAllTables()) {
            result.put(table.getName(), table);
        }
        return result;
    }

    /**
     * Gets table data for save operations.
     */
    Map<Long, Row> getTableData(Table table) {
        return table.data;
    }

    /**
     * Gets the index map for a table.
     */
    Map<String, BTree<?, ?>> getIndexMap(String tableName) {
        return catalogManager.getIndex(tableName);
    }

    /**
     * Creates an ObjectStore for object persistence operations.
     * 
     * @return ObjectStore instance for object storage operations
     */
    public ObjectStore createObjectStore() {
        checkClosed();
        return new ObjectStore(this);
    }

    /**
     * Finds an entity by its ID using the ObjectStore.
     * This is a convenience method that delegates to ObjectStore.find().
     *
     * @param clazz The entity class
     * @param id The ID to search for
     * @return The entity or null if not found
     */
    public <T> T find(Class<T> clazz, Object id) {
        checkClosed();
        return objectStore.find(clazz, id);
    }

    /**
     * Persists an entity using the ObjectStore.
     * This is a convenience method that delegates to ObjectStore.persist().
     *
     * @param entity The entity to persist
     * @return The generated ID
     */
    public <T> Object persist(T entity) {
        checkClosed();
        return objectStore.persist(entity);
    }

    /**
     * Persists an entity with a specific ID using the ObjectStore.
     * This is a convenience method that delegates to ObjectStore.persist(entity, id).
     *
     * @param entity The entity to persist
     * @param id The ID to use
     */
    public <T> void persist(T entity, Object id) {
        checkClosed();
        objectStore.persist(entity, id);
    }

    /**
     * Finds all entities of a given type using the ObjectStore.
     * This is a convenience method that delegates to ObjectStore.findAll().
     *
     * @param clazz The entity class
     * @return List of all entities of that type
     */
    public <T> List<T> findAll(Class<T> clazz) {
        checkClosed();
        return objectStore.findAll(clazz);
    }

    /**
     * Deletes an entity by its ID using the ObjectStore.
     * This is a convenience method that delegates to ObjectStore.remove().
     *
     * @param clazz The entity class
     * @param id The ID to delete
     * @return true if the entity was deleted
     */
    public <T> boolean remove(Class<T> clazz, Object id) {
        checkClosed();
        return objectStore.remove(clazz, id);
    }

    /**
     * Deletes an entity using the ObjectStore.
     * This is a convenience method that delegates to ObjectStore.remove().
     *
     * @param entity The entity to delete
     * @return true if the entity was deleted
     */
    public <T> boolean remove(T entity) {
        checkClosed();
        return objectStore.remove(entity);
    }

    /**
     * Updates an existing entity using the ObjectStore.
     * This is a convenience method that delegates to ObjectStore.update().
     *
     * @param entity The entity to update
     */
    public <T> void update(T entity) {
        checkClosed();
        objectStore.update(entity);
    }

    /**
     * Creates a BTree index on a specific column.
     */
    public <K extends Comparable<K>> void createIndex(String tableName, String indexName, String columnName) throws IOException {
        createIndex(tableName, indexName, columnName, false);
    }

    /**
     * Creates an index on a column (single column).
     */
    @SuppressWarnings("unchecked")
    public <K extends Comparable<K>> void createIndex(String tableName, String indexName, String columnName, boolean unique) throws IOException {
        checkClosed();
        // La tabla DEBE existir: antes se creaba un mapa local que nunca se
        // registraba en el catálogo y el índice se perdía en silencio.
        if (!catalogManager.hasTable(tableName)) {
            throw new IllegalStateException("No se puede crear el índice: la tabla '" + tableName + "' no existe");
        }
        Table table = catalogManager.getTable(tableName);
        if (table == null) {
            throw new IllegalStateException("No se puede crear el índice: la tabla '" + tableName + "' no existe");
        }

        // Register the index on the Table so the query planner can use it and
        // every insert/update/delete keeps it in sync. Table.createIndex()
        // also populates it from the rows that already exist.
        String previousIndexName = table.getIndexName(columnName);
        table.createIndex(indexName, columnName, unique);

        Map<String, BTree<?, ?>> tableIndexes = getIndexMap(tableName);
        if (tableIndexes == null) {
            // Registrar el mapa en el catálogo para que el índice sea visible
            tableIndexes = new java.util.concurrent.ConcurrentHashMap<>();
            catalogManager.registerIndex(tableName, tableIndexes);
        }
        // Share the same BTree instance: db.getIndex() then sees live data
        // instead of a stale snapshot taken at creation time.
        if (previousIndexName != null && !previousIndexName.equals(indexName)) {
            tableIndexes.remove(previousIndexName);
        }
        tableIndexes.put(indexName, table.getIndex(columnName));

        logger.info("Index '{}' created on table '{}' for column '{}' (unique={})", indexName, tableName, columnName, unique);
    }

    /**
     * Creates an index on one or more columns with optional uniqueness constraint.
     * For composite indexes, columnList should be comma-separated column names.
     * This method is package-private to avoid name clash with the generic version.
     */
    void createIndexInternal(String tableName, String indexName, String columnList, boolean unique) throws IOException {
        checkClosed();
        if (!catalogManager.hasTable(tableName)) {
            throw new IllegalStateException("No se puede crear el índice: la tabla '" + tableName + "' no existe");
        }
        Map<String, BTree<?, ?>> tableIndexes = getIndexMap(tableName);
        if (tableIndexes == null) {
            tableIndexes = new java.util.concurrent.ConcurrentHashMap<>();
            catalogManager.registerIndex(tableName, tableIndexes);
        }
        
        // Use raw type to avoid generic bounds issues with composite keys
        @SuppressWarnings("rawtypes")
        BTree btree = new BTree(indexName);
        tableIndexes.put(indexName, btree);
        
        // Index existing data
        Table table = catalogManager.getTable(tableName);
        if (table != null) {
            String[] columns = columnList.split(",");
            for (Row row : table.select(null)) {
                // For composite indexes, create a composite key
                Object keyValue;
                if (columns.length == 1) {
                    keyValue = row.get(columns[0].trim());
                } else {
                    // Create composite key as concatenated string
                    StringBuilder keyBuilder = new StringBuilder();
                    for (int i = 0; i < columns.length; i++) {
                        if (i > 0) keyBuilder.append("|");
                        Object val = row.get(columns[i].trim());
                        keyBuilder.append(val != null ? val.toString() : "");
                    }
                    keyValue = keyBuilder.toString();
                }
                
                if (keyValue != null) {
                    btree.insert((String) keyValue, row.getRowId());
                }
            }
        }
        logger.info("Index '{}' created on table '{}' for column(s) '{}' (unique={})", indexName, tableName, columnList, unique);
    }

    /**
     * Gets an index by table and index name.
     */
    @SuppressWarnings("unchecked")
    public <K extends Comparable<K>> BTree<K, Long> getIndex(String tableName, String indexName) {
        Map<String, BTree<?, ?>> tableIndexes = getIndexMap(tableName);
        if (tableIndexes == null) return null;
        return (BTree<K, Long>) tableIndexes.get(indexName);
    }

    private void checkClosed() {
        if (closed) {
            throw new IllegalStateException("DeskDB está cerrada");
        }
    }

    @SuppressWarnings("unchecked")
    private void loadFromFile() throws IOException {
        // Use write lock since we're modifying data structures during load
        dbLock.writeLock().lock();
        try {
            byte[] content = Files.readAllBytes(dbPath);
            if (content.length > 0) {
                ByteArrayInputStream bais = new ByteArrayInputStream(content);
                bais.mark(content.length); // mark(0) para rebobinar si no hay cabecera v1
                DataInputStream in = new DataInputStream(bais);
                
                // Detectar formato por CABECERA (magic + version), no por heurísticas.
                boolean legacy;
                short version = 0;
                int firstInt = in.readInt();
                if (firstInt == MAGIC) {
                    version = in.readShort();
                    if (version < MIN_FORMAT_VERSION || version > FORMAT_VERSION) {
                        throw new IOException("Versión de formato .deskdb no soportada: " + version +
                                " (esta build soporta v" + MIN_FORMAT_VERSION + "..v" + FORMAT_VERSION + ")");
                    }
                    legacy = false;
                } else {
                    // Sin cabecera: archivo legacy v0 (schemaCount era el primer int).
                    logger.warn("Archivo .deskdb sin cabecera de versión (formato legacy v0). " +
                            "Será migrado a v1 en el próximo guardado.");
                    bais.reset();
                    legacy = true;
                }
                
                // Read number of schemas
                int schemaCount = in.readInt();
                for (int i = 0; i < schemaCount; i++) {
                    String tableName = in.readUTF();
                    int columnCount = in.readInt();
                    Column[] columns = new Column[columnCount];
                    for (int j = 0; j < columnCount; j++) {
                        String colName = in.readUTF();
                        DataType dataType = DataType.valueOf(in.readUTF());
                        boolean primaryKey = in.readBoolean();
                        boolean notNull = in.readBoolean();
                        // Formato v1: campos fijos y siempre presentes (sin available()).
                        boolean unique = in.readBoolean();
                        Object defaultValue = null;
                        boolean hasDefault = in.readBoolean();
                        if (hasDefault) {
                            // Defaults solo soportan tipos primitivos y String.
                            // En legacy v0 los códigos venían del esquema antiguo de defaults.
                            defaultValue = readValue(in, legacy);
                        }
                        // Use atomic deserialization method to ensure immutability
                        columns[j] = Column.deserialize(colName, dataType, primaryKey, notNull, unique, defaultValue);
                    }
                    TableSchema schema = new TableSchema(tableName, List.of(columns));
                    catalogManager.registerSchema(schema);
                    
                    // Create table
                    Table table = new Table(tableName, List.of(columns), dbPath.toString());
                    table.setDb(this);
                    catalogManager.registerTable(table);
                    catalogManager.registerIndex(tableName, new java.util.concurrent.ConcurrentHashMap<>());
                }
                
                // v2: index definitions. They are applied after the rows are
                // loaded so the B-trees are populated from the actual data.
                List<IndexDefinition> indexDefinitions = new ArrayList<>();
                if (version >= 2) {
                    int indexCount = in.readInt();
                    for (int i = 0; i < indexCount; i++) {
                        indexDefinitions.add(new IndexDefinition(
                                in.readUTF(), in.readUTF(), in.readUTF(), in.readBoolean()));
                    }
                }

                // Read data from each table directly (matches write format)
                while (in.available() >= 2) { // readUTF necesita al menos 2 bytes (longitud)
                    String tableName = in.readUTF();
                    int rowCount = in.readInt();
                    logger.debug("Loading {} rows from table {}", rowCount, tableName);
                    
                    Table table = catalogManager.getTable(tableName);
                    if (table != null) {
                        for (int i = 0; i < rowCount; i++) {
                            long rowId = in.readLong();
                            int valueCount = in.readInt();
                            Map<String, Object> values = new java.util.HashMap<>();
                            
                            for (int j = 0; j < valueCount; j++) {
                                String key = in.readUTF();
                                Object value = readValue(in, legacy);
                                values.put(key, value);
                                logger.trace("  {} = {} [type={}]", key, value, value != null ? value.getClass().getSimpleName() : "null");
                            }
                            
                            Row row = new Row(rowId, values);
                            table.getData().put(rowId, row);
                            logger.debug("  Loaded row {} with {} values", rowId, valueCount);
                        }
                    } else {
                        logger.warn("Table {} not found in catalog, skipping {} rows", tableName, rowCount);
                    }
                }
                
                // Rows were inserted directly into the backing maps, bypassing
                // Table.insert: repair indexes and the row-id counter so queries
                // and subsequent inserts behave as if the data had been inserted
                // normally.
                for (Table table : catalogManager.getAllTables()) {
                    table.rebuildIndexesAfterLoad();
                }

                // Re-create the persisted secondary indexes now that the rows
                // are in place, so their B-trees are populated.
                for (IndexDefinition def : indexDefinitions) {
                    if (catalogManager.getTable(def.table) == null) {
                        logger.warn("Index '{}' references missing table '{}', skipping",
                                def.index, def.table);
                        continue;
                    }
                    try {
                        createIndex(def.table, def.index, def.column, def.unique);
                    } catch (Exception e) {
                        logger.warn("Failed to restore index '{}' on table '{}': {}",
                                def.index, def.table, e.getMessage());
                    }
                }

                logger.info("Data loaded from file: {} tables processed", catalogManager.getAllTables().size());
                
                in.close();
                logger.info("Schemas and data loaded from {}", dbPath);
            }
        } catch (Exception e) {
            // NO degradar silenciosamente a BD vacía: eso provocaría que el próximo
            // saveToFile() sobrescriba datos reales. Propagar: el constructor cierra
            // el WAL y lanza, impidiendo abrir una BD corrupta/ilegible.
            throw new IOException("Failed to load database file '" + dbPath.toAbsolutePath() +
                    "'. Refusing to open to avoid overwriting potentially valid data.", e);
        } finally {
            dbLock.writeLock().unlock();
        }
    }
    
    private Object readValue(DataInputStream in) throws IOException {
        return readValue(in, false);
    }

    /**
     * Lee un valor serializado. En formato v1 los códigos son los explícitos (T_*).
     * En archivos legacy v0 se usaban ordinales de DataType y el esquema antiguo de
     * defaults; con legacy=true se reinterpretan a los códigos canónicos.
     */
    private Object readValue(DataInputStream in, boolean legacy) throws IOException {
        byte typeCode = in.readByte();
        if (legacy && typeCode >= 0) {
            typeCode = legacyOrdinalToCode(typeCode);
        }
        
        switch (typeCode) {
            case T_NULL:
                return null;
            case T_STRING:
                return in.readUTF();
            case T_INT:
                return in.readInt();
            case T_LONG:
                return in.readLong();
            case T_DOUBLE:
                return in.readDouble();
            case T_BOOLEAN:
                return in.readBoolean();
            case T_DECIMAL:
                return new java.math.BigDecimal(in.readUTF());
            case T_DATE:
                return new java.util.Date(in.readLong());
            case T_TIMESTAMP: {
                long tsMillis = in.readLong();
                int nanos = in.readInt();
                java.sql.Timestamp ts = new java.sql.Timestamp(tsMillis);
                ts.setNanos(nanos);
                return ts;
            }
            case T_BLOB: {
                int blobLen = in.readInt();
                if (blobLen < 0) {
                    throw new IOException("Tamaño de BLOB negativo/corrupto: " + blobLen);
                }
                byte[] blobData = new byte[blobLen];
                in.readFully(blobData);
                return blobData;
            }
            case T_JSON:
                return in.readUTF();
            default:
                // Error claro: nunca devolver null silencioso ante dato corrupto
                throw new IOException("Código de tipo desconocido o corrupto en archivo .deskdb: " + typeCode);
        }
    }

    /**
     * Mapea los códigos legacy v0 (ordinales de DataType y esquema de defaults antiguo)
     * a los códigos explícitos canónicos. Solo para lectura de compatibilidad.
     */
    private static byte legacyOrdinalToCode(byte legacyCode) {
        switch (legacyCode) {
            case 0: return T_STRING;   // ordinal STRING / default STRING
            case 1: return T_INT;      // ordinal INT / default INTEGER
            case 2: return T_LONG;     // ordinal LONG / default LONG
            case 3: return T_DOUBLE;   // ordinal DOUBLE / default DOUBLE
            case 4: return T_BOOLEAN;  // ordinal DECIMAL / default BOOLEAN
            case 5: return T_BOOLEAN;  // ordinal BOOLEAN
            case 6: return T_DATE;     // ordinal DATE
            case 7: return T_TIMESTAMP;// ordinal TIMESTAMP
            case 8: return T_BLOB;     // ordinal BLOB
            case 9: return T_JSON;     // ordinal JSON
            default: return legacyCode;
        }
    }

    /**
     * Indica si hay contenido persistente (esquemas o tablas) que deba guardarse.
     * Sustituye al antiguo chequeo "¿existe el archivo?", que impedía persistir
     * BD nuevas con esquema pero sin filas.
     */
    private boolean hasContentToSave() {
        return !catalogManager.getAllSchemas().isEmpty() || !catalogManager.getAllTables().isEmpty();
    }

    /**
     * Saves the database to disk using atomic write for crash safety.
     * Streams data directly to file to avoid OutOfMemoryError on large databases.
     * Public for ObjectStore access.
     * @throws IOException if there is an IO error
     */
    private List<IndexDefinition> collectIndexDefinitions() {
        List<IndexDefinition> definitions = new ArrayList<>();
        for (Table table : catalogManager.getAllTables()) {
            for (Map.Entry<String, String> entry : table.getIndexColumns().entrySet()) {
                String column = entry.getKey();
                if (table.isDeclaredKeyColumn(column)) {
                    continue; // PK/UNIQUE indexes are recreated from the schema
                }
                definitions.add(new IndexDefinition(
                        table.getName(), entry.getValue(), column, table.isUniqueColumn(column)));
            }
        }
        definitions.sort(java.util.Comparator
                .comparing((IndexDefinition d) -> d.table)
                .thenComparing(d -> d.column)
                .thenComparing(d -> d.index));
        return definitions;
    }

    private static final class IndexDefinition {
        final String table;
        final String index;
        final String column;
        final boolean unique;

        IndexDefinition(String table, String index, String column, boolean unique) {
            this.table = table;
            this.index = index;
            this.column = column;
            this.unique = unique;
        }
    }

    public void saveToFile() throws IOException {
        // Don't save if in-memory-only mode
        if (inMemoryOnly) {
            logger.debug("Skipping save for in-memory database");
            return;
        }
        
        // Use write lock for exclusive access during save
        dbLock.writeLock().lock();
        try {
            // ATOMIC WRITE: Stream directly to temp file (no ByteArrayOutputStream to avoid OOM)
            Path tempPath = dbPath.resolveSibling(dbPath.getFileName().toString() + ".tmp");
            
            try (FileOutputStream fos = new FileOutputStream(tempPath.toFile());
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(fos))) {
                
                // Cabecera de formato: magic + versión. Establece un contrato explícito
                // para el archivo .deskdb y permite detectar corrupción/incompatibilidad
                // al abrir, en lugar de heurísticas sobre bytes restantes.
                out.writeInt(MAGIC);
                out.writeShort(FORMAT_VERSION);
                
                // Save number of schemas
                out.writeInt(catalogManager.getAllSchemas().size());
                
                // Save each schema
                for (TableSchema schema : catalogManager.getAllSchemas()) {
                    out.writeUTF(schema.getName());
                    
                    // Save schema columns
                    List<Column> columns = schema.getColumnsList();
                    out.writeInt(columns.size());
                    for (Column col : columns) {
                        out.writeUTF(col.getName());
                        out.writeUTF(col.getType().name());
                        out.writeBoolean(col.isPrimaryKey());
                        out.writeBoolean(col.isNotNull());
                        out.writeBoolean(col.isUnique());
                        
                        // Save default value
                        Object defaultValue = col.getDefaultValue();
                        if (defaultValue != null) {
                            out.writeBoolean(true);
                            writeValue(out, defaultValue);
                        } else {
                            out.writeBoolean(false);
                        }
                    }
                }
                
                // Index definitions (v2). They are re-created after the rows are
                // loaded so the B-trees are populated from the actual data.
                List<IndexDefinition> indexDefinitions = collectIndexDefinitions();
                out.writeInt(indexDefinitions.size());
                for (IndexDefinition def : indexDefinitions) {
                    out.writeUTF(def.table);
                    out.writeUTF(def.index);
                    out.writeUTF(def.column);
                    out.writeBoolean(def.unique);
                }

                // Save data from each table directly to file (streaming, no intermediate buffer)
                for (Table table : catalogManager.getAllTables()) {
                    Map<Long, Row> tableData = getTableData(table);
                    
                    // Write table marker
                    out.writeUTF(table.getName());
                    out.writeInt(tableData.size());
                    
                    // Write each row directly from internal map, ordenado por rowId
                    // para garantizar salida determinista (reproducibilidad y diffs byte a byte)
                    java.util.List<Map.Entry<Long, Row>> orderedRows =
                        new java.util.ArrayList<>(tableData.entrySet());
                    orderedRows.sort(java.util.Comparator.comparingLong(Map.Entry::getKey));
                    for (Map.Entry<Long, Row> rowEntry : orderedRows) {
                        Row row = rowEntry.getValue();
                        out.writeLong(row.getRowId());
                        // Orden determinista TAMBIÉN por nombre de columna: un LinkedHashMap
                        // reconstruido al recargar no garantiza el mismo orden de inserción,
                        // lo que rompería la reproducibilidad byte a byte del formato v1.
                        Map<String, Object> values = new java.util.TreeMap<>(row.getValues());
                        out.writeInt(values.size());
                        for (Map.Entry<String, Object> valEntry : values.entrySet()) {
                            out.writeUTF(valEntry.getKey());
                            writeValue(out, valEntry.getValue());
                        }
                    }
                }
                out.flush();
                fos.getChannel().force(true);
            }
            
            // Atomically replace the original file with the temp file
            Files.move(tempPath, dbPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING, 
                      java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            
            // The rename must be durable too, otherwise a crash can bring back
            // the old file after the WAL has already been truncated.
            fsyncDirectory(dbPath.getParent());

            logger.debug("Database saved atomically to {}", dbPath);
        } catch (IOException e) {
            // Clean up temp file if it exists
            Path tempPath = dbPath.resolveSibling(dbPath.getFileName().toString() + ".tmp");
            if (Files.exists(tempPath)) {
                try {
                    Files.delete(tempPath);
                } catch (IOException ex) {
                    logger.warn("Failed to delete temp file after error", ex);
                }
            }
            throw e;
        } finally {
            dbLock.writeLock().unlock();
        }
    }
    
    /**
     * Forces the directory entry that contains {@code dbPath} to stable storage.
     * Renaming a file is atomic, but on POSIX systems the rename is only durable
     * after the parent directory is fsynced. Unsupported platforms (e.g. Windows,
     * where directories cannot be opened as channels) are ignored.
     */
    private void fsyncDirectory(Path dir) {
        if (dir == null) {
            return;
        }
        try (java.nio.channels.FileChannel channel =
                     java.nio.channels.FileChannel.open(dir, java.nio.file.StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            logger.debug("Directory fsync not supported for {}: {}", dir, e.getMessage());
        }
    }

    private void writeValue(DataOutputStream out, Object value) throws IOException {
        if (value == null) {
            // Write NULL marker
            out.writeByte(T_NULL);
            return;
        }
        
        // Códigos de tipo EXPLÍCITOS (estables por contrato, no ordinal()).
        // IMPORTANTE: java.sql.Timestamp extiende java.util.Date, por lo que
        // Timestamp DEBE comprobarse ANTES que Date; si no, se serializa como
        // DATE y se pierden los nanosegundos.
        if (value instanceof Boolean) {
            out.writeByte(T_BOOLEAN);
            out.writeBoolean((Boolean) value);
        } else if (value instanceof Integer) {
            out.writeByte(T_INT);
            out.writeInt((Integer) value);
        } else if (value instanceof Long) {
            out.writeByte(T_LONG);
            out.writeLong((Long) value);
        } else if (value instanceof Double) {
            out.writeByte(T_DOUBLE);
            out.writeDouble((Double) value);
        } else if (value instanceof String) {
            out.writeByte(T_STRING);
            out.writeUTF((String) value);
        } else if (value instanceof java.math.BigDecimal) {
            out.writeByte(T_DECIMAL);
            out.writeUTF(((java.math.BigDecimal) value).toPlainString());
        } else if (value instanceof java.sql.Timestamp) {
            out.writeByte(T_TIMESTAMP);
            out.writeLong(((java.sql.Timestamp) value).getTime());
            out.writeInt(((java.sql.Timestamp) value).getNanos());
        } else if (value instanceof java.util.Date) {
            out.writeByte(T_DATE);
            out.writeLong(((java.util.Date) value).getTime());
        } else if (value instanceof byte[]) {
            out.writeByte(T_BLOB);
            byte[] blobData = (byte[]) value;
            out.writeInt(blobData.length);
            out.write(blobData);
        } else {
            // Fallback: serialize as JSON string
            out.writeByte(T_JSON);
            out.writeUTF(value.toString());
        }
    }

}
