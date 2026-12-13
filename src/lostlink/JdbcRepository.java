package lostlink;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.*;

/**
 * DAO-style MySQL storage for LostLink users, items and claims.
 *
 * How it fits in: the DataStore (.ser file) is still the main storage the app reads from.
 * Every change is also written to MySQL here (write-through), so MySQL always holds a full, queryable copy.
 * If MySQL is down, the app keeps working and remembers that a sync is needed.
 *
 * Rules followed everywhere in this class:
 *  - every SQL statement that uses a value uses a PreparedStatement with ? parameters (no string concatenation);
 *  - connections, statements and result sets are closed with try-with-resources;
 *  - multi-statement changes run in one transaction (commit on success, rollback on any error);
 *  - the lock order is always DB lock -> store lock, and JDBC is never called while holding the store lock.
 */
public final class JdbcRepository {
    private JdbcRepository() { }

    /** Serialises all MySQL writes so an older snapshot can never overwrite a newer change. */
    private static final Object WRITE_LOCK = new Object();
    private static final int BATCH_SIZE = 200;
    private static final int SEARCH_LIMIT = 100;

    // ---------------------------------------------------------------- SQL (kept in constants so they are easy to review)
    static final String CREATE_USERS = "CREATE TABLE IF NOT EXISTS users ("
            + "user_id VARCHAR(20) NOT NULL PRIMARY KEY, "
            + "name VARCHAR(100) NOT NULL, "
            + "email VARCHAR(150) NOT NULL, "
            + "password_hash VARCHAR(255) NOT NULL, "
            + "is_admin BOOLEAN NOT NULL DEFAULT FALSE, "
            + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
            + "UNIQUE KEY uq_users_email (email)"
            + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
    static final String CREATE_ITEMS = "CREATE TABLE IF NOT EXISTS items ("
            + "item_id VARCHAR(20) NOT NULL PRIMARY KEY, "
            + "owner_id VARCHAR(20) NOT NULL, "
            + "name VARCHAR(100) NOT NULL, "
            + "category VARCHAR(50) NOT NULL, "
            + "description TEXT NOT NULL, "
            + "location VARCHAR(100) NOT NULL, "
            + "item_date DATE NOT NULL, "
            + "item_type VARCHAR(10) NOT NULL, "
            + "status VARCHAR(10) NOT NULL, "
            + "updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP, "
            + "KEY idx_items_status (status), "
            + "KEY idx_items_date (item_date), "
            + "CONSTRAINT fk_items_owner FOREIGN KEY (owner_id) REFERENCES users (user_id)"
            + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
    static final String CREATE_CLAIMS = "CREATE TABLE IF NOT EXISTS claims ("
            + "claim_id VARCHAR(20) NOT NULL PRIMARY KEY, "
            + "item_id VARCHAR(20) NOT NULL, "
            + "claimant_id VARCHAR(20) NOT NULL, "
            + "proof TEXT NOT NULL, "
            + "status VARCHAR(10) NOT NULL, "
            + "submitted_at DATETIME NOT NULL, "
            + "KEY idx_claims_status (status), "
            + "CONSTRAINT fk_claims_item FOREIGN KEY (item_id) REFERENCES items (item_id) ON DELETE CASCADE, "
            + "CONSTRAINT fk_claims_user FOREIGN KEY (claimant_id) REFERENCES users (user_id)"
            + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";

    static final String UPSERT_USER = "INSERT INTO users (user_id, name, email, password_hash, is_admin) VALUES (?, ?, ?, ?, ?) "
            + "ON DUPLICATE KEY UPDATE name = VALUES(name), email = VALUES(email), "
            + "password_hash = VALUES(password_hash), is_admin = VALUES(is_admin)";
    static final String UPSERT_ITEM = "INSERT INTO items (item_id, owner_id, name, category, description, location, "
            + "item_date, item_type, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON DUPLICATE KEY UPDATE owner_id = VALUES(owner_id), name = VALUES(name), category = VALUES(category), "
            + "description = VALUES(description), location = VALUES(location), item_date = VALUES(item_date), "
            + "item_type = VALUES(item_type), status = VALUES(status)";
    static final String UPSERT_CLAIM = "INSERT INTO claims (claim_id, item_id, claimant_id, proof, status, submitted_at) "
            + "VALUES (?, ?, ?, ?, ?, ?) "
            + "ON DUPLICATE KEY UPDATE item_id = VALUES(item_id), claimant_id = VALUES(claimant_id), "
            + "proof = VALUES(proof), status = VALUES(status), submitted_at = VALUES(submitted_at)";

    static final String UPDATE_ITEM_STATUS = "UPDATE items SET status = ? WHERE item_id = ?";
    static final String DELETE_ITEM = "DELETE FROM items WHERE item_id = ?";

    private static final String ITEM_COLUMNS = "item_id, owner_id, name, category, description, location, item_date, item_type, status";
    static final String SELECT_USERS = "SELECT user_id, name, email, password_hash, is_admin FROM users ORDER BY user_id";
    static final String SELECT_ITEMS = "SELECT " + ITEM_COLUMNS + " FROM items ORDER BY item_id";
    static final String SELECT_CLAIMS = "SELECT claim_id, item_id, claimant_id, proof, status, submitted_at FROM claims ORDER BY claim_id";
    static final String SELECT_ITEM_BY_ID = "SELECT " + ITEM_COLUMNS + " FROM items WHERE item_id = ?";
    static final String SEARCH_ITEMS = "SELECT " + ITEM_COLUMNS + " FROM items "
            + "WHERE (? = '' OR LOWER(name) LIKE ? OR LOWER(category) LIKE ? OR LOWER(location) LIKE ?) "
            + "AND (? = '' OR status = ?) AND (? = '' OR item_type = ?) "
            + "ORDER BY item_date DESC, item_id LIMIT ?";
    static final String COUNT_BY_STATUS = "SELECT status, COUNT(*) AS total FROM items GROUP BY status";
    static final String COUNT_USERS = "SELECT COUNT(*) FROM users";
    static final String COUNT_ITEMS = "SELECT COUNT(*) FROM items";
    static final String COUNT_CLAIMS = "SELECT COUNT(*) FROM claims";

    // ---------------------------------------------------------------- results
    public record SyncResult(boolean ok, int users, int items, int claims) { }
    public record RestoreResult(boolean ok, int users, int items, int claims, int skipped) { }

    @FunctionalInterface private interface SqlWork { void run(Connection connection) throws SQLException; }
    @FunctionalInterface private interface SqlQuery<T> { T run(Connection connection) throws SQLException; }

    // ================================================================= schema
    /** Creates the tables if they do not exist. Called once by JdbcHistoryManager.initialize(). */
    static void createSchema(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(CREATE_USERS);
            statement.executeUpdate(CREATE_ITEMS);
            statement.executeUpdate(CREATE_CLAIMS);
        }
    }

    // ================================================================= CREATE / UPDATE (upsert)
    public static boolean saveUser(User user) {
        return write("save user " + user.getId(), c -> {
            try (PreparedStatement ps = c.prepareStatement(UPSERT_USER)) { bindUser(ps, user); ps.executeUpdate(); }
        });
    }

    public static boolean saveItem(Item item) {
        return write("save item " + item.getId(), c -> {
            try (PreparedStatement ps = c.prepareStatement(UPSERT_ITEM)) { bindItem(ps, item); ps.executeUpdate(); }
        });
    }

    public static boolean saveClaim(Claim claim) {
        return write("save claim " + claim.getId(), c -> {
            try (PreparedStatement ps = c.prepareStatement(UPSERT_CLAIM)) { bindClaim(ps, claim); ps.executeUpdate(); }
        });
    }

    /** Saves several items in one transaction. */
    public static boolean saveItems(Collection<Item> items) {
        return transaction("save " + items.size() + " items", c -> {
            try (PreparedStatement ps = c.prepareStatement(UPSERT_ITEM)) {
                int pending = 0;
                for (Item item : items) {
                    bindItem(ps, item); ps.addBatch();
                    if (++pending % BATCH_SIZE == 0) ps.executeBatch();
                }
                ps.executeBatch();
            }
        });
    }

    /**
     * Saves a claim together with the items it changed, as ONE transaction: either everything is stored
     * or nothing is (for example when a claim is approved and two items become RETURNED).
     */
    public static boolean saveItemsAndClaim(Collection<Item> items, Claim claim) {
        return transaction("save claim " + claim.getId(), c -> {
            try (PreparedStatement ps = c.prepareStatement(UPSERT_ITEM)) {
                for (Item item : items) { bindItem(ps, item); ps.executeUpdate(); }
            }
            try (PreparedStatement ps = c.prepareStatement(UPSERT_CLAIM)) { bindClaim(ps, claim); ps.executeUpdate(); }
        });
    }

    /**
     * Pushes ALL local users, items and claims to MySQL in one transaction (insert new, update changed).
     * It never deletes anything from MySQL, so an empty local store can never wipe the database.
     */
    public static SyncResult syncAll(DataStore store) {
        if (!JdbcHistoryManager.isAvailable()) {
            if (JdbcHistoryManager.isEnabled()) JdbcHistoryManager.markUnsynced();
            return new SyncResult(false, 0, 0, 0);
        }
        int[] counts = new int[3];
        boolean ok = transaction("full sync", c -> {
            List<User> users; List<Item> items; List<Claim> claims;
            synchronized (store) {   // one consistent snapshot; the JDBC work happens after this block
                users = new ArrayList<>(store.users().values());
                items = new ArrayList<>(store.items().values());
                claims = new ArrayList<>(store.claims().values());
            }
            try (PreparedStatement ps = c.prepareStatement(UPSERT_USER)) {
                int pending = 0;
                for (User u : users) { bindUser(ps, u); ps.addBatch(); if (++pending % BATCH_SIZE == 0) ps.executeBatch(); }
                ps.executeBatch();
            }
            try (PreparedStatement ps = c.prepareStatement(UPSERT_ITEM)) {
                int pending = 0;
                for (Item i : items) { bindItem(ps, i); ps.addBatch(); if (++pending % BATCH_SIZE == 0) ps.executeBatch(); }
                ps.executeBatch();
            }
            try (PreparedStatement ps = c.prepareStatement(UPSERT_CLAIM)) {
                int pending = 0;
                for (Claim cl : claims) { bindClaim(ps, cl); ps.addBatch(); if (++pending % BATCH_SIZE == 0) ps.executeBatch(); }
                ps.executeBatch();
            }
            counts[0] = users.size(); counts[1] = items.size(); counts[2] = claims.size();
        });
        if (ok) JdbcHistoryManager.clearUnsynced();
        return new SyncResult(ok, counts[0], counts[1], counts[2]);
    }

    /** Runs a full sync only if an earlier write failed. Used by the background auto-save thread. */
    public static void syncIfNeeded(DataStore store) {
        if (JdbcHistoryManager.isAvailable() && JdbcHistoryManager.needsSync()) {
            SyncResult result = syncAll(store);
            if (result.ok()) System.out.println("\n[MySQL] Pending changes were synchronised.");
        }
    }

    // ================================================================= UPDATE (single column)
    /** UPDATE items SET status = ?. Returns the number of changed rows (0 = no such row in MySQL), or -1 on error. */
    public static int updateItemStatus(String itemId, Item.Status status) {
        int[] rows = { -1 };
        boolean ok = write("update status of " + itemId, c -> {
            try (PreparedStatement ps = c.prepareStatement(UPDATE_ITEM_STATUS)) {
                ps.setString(1, status.name());
                ps.setString(2, itemId);
                rows[0] = ps.executeUpdate();
            }
        });
        return ok ? rows[0] : -1;
    }

    // ================================================================= DELETE
    /** Deletes an item (its claims are removed by the database through ON DELETE CASCADE). Returns deleted rows, or -1. */
    public static int deleteItem(String itemId) {
        int[] rows = { -1 };
        boolean ok = write("delete item " + itemId, c -> {
            try (PreparedStatement ps = c.prepareStatement(DELETE_ITEM)) {
                ps.setString(1, itemId);
                rows[0] = ps.executeUpdate();
            }
        });
        return ok ? rows[0] : -1;
    }

    // ================================================================= READ
    /** Reads one item from MySQL, or returns null if it is not there (or MySQL cannot be read). */
    public static Item findItem(String itemId) {
        if (!JdbcHistoryManager.requireAvailable()) return null;
        return read("read item " + itemId, c -> {
            try (PreparedStatement ps = c.prepareStatement(SELECT_ITEM_BY_ID)) {
                ps.setString(1, itemId);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? mapItem(rs) : null; }
            }
        }, null);
    }

    /** Searches MySQL. Empty keyword/status/type mean "any". The keyword matches name, category or location. */
    public static List<Item> search(String keyword, String status, String type) {
        if (!JdbcHistoryManager.requireAvailable()) return Collections.emptyList();
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        String pattern = "%" + escapeLike(kw) + "%";
        String st = status == null ? "" : status.trim().toUpperCase();
        String ty = type == null ? "" : type.trim().toUpperCase();
        return read("search items", c -> {
            try (PreparedStatement ps = c.prepareStatement(SEARCH_ITEMS)) {
                ps.setString(1, kw);
                ps.setString(2, pattern);
                ps.setString(3, pattern);
                ps.setString(4, pattern);
                ps.setString(5, st);
                ps.setString(6, st);
                ps.setString(7, ty);
                ps.setString(8, ty);
                ps.setInt(9, SEARCH_LIMIT);
                List<Item> found = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        try { found.add(mapItem(rs)); }
                        catch (IllegalArgumentException e) { System.out.println("Skipped a damaged MySQL row: " + e.getMessage()); }
                    }
                }
                return found;
            }
        }, Collections.<Item>emptyList());
    }

    /** Number of items per status, using GROUP BY. Returns an empty map if MySQL cannot be read. */
    public static Map<String, Integer> countItemsByStatus() {
        if (!JdbcHistoryManager.requireAvailable()) return Collections.emptyMap();
        return read("count items by status", c -> {
            Map<String, Integer> result = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement(COUNT_BY_STATUS); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.put(rs.getString("status"), rs.getInt("total"));
            }
            return result;
        }, Collections.<String, Integer>emptyMap());
    }

    /** Row counts {users, items, claims}, or null if MySQL cannot be read. */
    public static long[] countRows() {
        if (!JdbcHistoryManager.isAvailable()) return null;
        return read("count rows", c -> {
            long[] counts = new long[3];
            String[] sql = { COUNT_USERS, COUNT_ITEMS, COUNT_CLAIMS };
            for (int i = 0; i < sql.length; i++) {
                try (PreparedStatement ps = c.prepareStatement(sql[i]); ResultSet rs = ps.executeQuery()) {
                    counts[i] = rs.next() ? rs.getLong(1) : 0;
                }
            }
            return counts;
        }, null);
    }

    /**
     * Copies records that exist in MySQL but are missing locally into the DataStore
     * (useful if the .ser file was lost). Existing local records are never overwritten.
     */
    public static RestoreResult restoreMissing(DataStore store) {
        if (!JdbcHistoryManager.requireAvailable()) return new RestoreResult(false, 0, 0, 0, 0);
        List<User> users = new ArrayList<>();
        List<Item> items = new ArrayList<>();
        List<Claim> claims = new ArrayList<>();
        int[] skipped = { 0 };
        boolean ok = read("restore", c -> {
            try (PreparedStatement ps = c.prepareStatement(SELECT_USERS); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    users.add(new User(rs.getString("user_id"), rs.getString("name"), rs.getString("email"),
                            rs.getString("password_hash"), rs.getBoolean("is_admin")));
                }
            }
            try (PreparedStatement ps = c.prepareStatement(SELECT_ITEMS); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    try { items.add(mapItem(rs)); } catch (IllegalArgumentException e) { skipped[0]++; }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(SELECT_CLAIMS); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    try {
                        claims.add(new Claim(rs.getString("claim_id"), rs.getString("item_id"), rs.getString("claimant_id"),
                                rs.getString("proof"), rs.getTimestamp("submitted_at").toLocalDateTime(),
                                Claim.Status.valueOf(rs.getString("status"))));
                    } catch (IllegalArgumentException | NullPointerException e) { skipped[0]++; }
                }
            }
            return Boolean.TRUE;
        }, Boolean.FALSE);
        if (!ok) return new RestoreResult(false, 0, 0, 0, 0);

        int addedUsers = 0, addedItems = 0, addedClaims = 0;
        synchronized (store) {
            for (User u : users) {
                if (!store.users().containsKey(u.getId()) && !store.emailExists(u.getEmail())) { store.addUser(u); addedUsers++; }
            }
            for (Item i : items) {
                if (store.items().containsKey(i.getId())) continue;
                if (!store.users().containsKey(i.getOwnerId())) { skipped[0]++; continue; }
                store.addItem(i); addedItems++;
            }
            for (Claim cl : claims) {
                if (store.claims().containsKey(cl.getId())) continue;
                if (!store.items().containsKey(cl.getItemId()) || !store.users().containsKey(cl.getClaimantId())) { skipped[0]++; continue; }
                store.addClaim(cl); addedClaims++;
            }
        }
        return new RestoreResult(true, addedUsers, addedItems, addedClaims, skipped[0]);
    }

    // ================================================================= METADATA
    /** Shows database/driver details (DatabaseMetaData) and every table's columns (ResultSetMetaData). */
    public static void printDatabaseInfo() {
        if (!JdbcHistoryManager.requireAvailable()) return;
        try (Connection c = JdbcHistoryManager.openConnection()) {
            DatabaseMetaData meta = c.getMetaData();
            System.out.println("\n--- MYSQL DATABASE INFORMATION ---");
            System.out.println("Product : " + meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion());
            System.out.println("Driver  : " + meta.getDriverName() + " " + meta.getDriverVersion());
            System.out.println("URL     : " + meta.getURL());
            System.out.println("User    : " + meta.getUserName());
            String[] tables = { "users", "items", "claims", "activity_history" };
            for (String table : tables) {
                // Table names come from the fixed list above, never from user input.
                try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + table + " LIMIT 0");
                     ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData rsm = rs.getMetaData();
                    StringBuilder columns = new StringBuilder();
                    for (int i = 1; i <= rsm.getColumnCount(); i++) {
                        if (i > 1) columns.append(", ");
                        columns.append(rsm.getColumnName(i)).append(" (").append(rsm.getColumnTypeName(i)).append(')');
                    }
                    System.out.println("Table " + table + " [" + rsm.getColumnCount() + " columns]: " + columns);
                }
            }
            long[] rows = countRows();
            if (rows != null) System.out.println("Rows    : users=" + rows[0] + ", items=" + rows[1] + ", claims=" + rows[2]
                    + ", history=" + JdbcHistoryManager.countEvents());
        } catch (SQLException e) {
            System.out.println("Could not read database information: " + JdbcHistoryManager.describe(e));
        }
    }

    // ================================================================= internals
    /** Runs a write in its own connection under the write lock. Marks "sync needed" if it fails. */
    private static boolean write(String action, SqlWork work) {
        if (!JdbcHistoryManager.isAvailable()) {
            if (JdbcHistoryManager.isEnabled()) JdbcHistoryManager.markUnsynced();
            return false;
        }
        synchronized (WRITE_LOCK) {
            try (Connection c = JdbcHistoryManager.openConnection()) {
                work.run(c);
                return true;
            } catch (SQLException e) {
                JdbcHistoryManager.markUnsynced();
                System.out.println("Warning: MySQL could not " + action + ": " + JdbcHistoryManager.describe(e));
            } catch (RuntimeException e) {
                JdbcHistoryManager.markUnsynced();
                System.out.println("Warning: MySQL could not " + action + ": " + e);
            }
            return false;
        }
    }

    /** Like write(), but auto-commit is off: commit if all steps worked, rollback if any step failed. */
    private static boolean transaction(String action, SqlWork work) {
        return write(action, c -> {
            c.setAutoCommit(false);
            try {
                work.run(c);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                try { c.rollback(); } catch (SQLException rollbackError) { e.addSuppressed(rollbackError); }
                throw e;
            }
        });
    }

    private static <T> T read(String action, SqlQuery<T> query, T fallback) {
        try (Connection c = JdbcHistoryManager.openConnection()) {
            return query.run(c);
        } catch (SQLException e) {
            System.out.println("Could not " + action + " in MySQL: " + JdbcHistoryManager.describe(e));
        } catch (RuntimeException e) {
            System.out.println("Could not " + action + " in MySQL: " + e);
        }
        return fallback;
    }

    private static void bindUser(PreparedStatement ps, User u) throws SQLException {
        ps.setString(1, JdbcHistoryManager.clip(u.getId(), 20));
        ps.setString(2, JdbcHistoryManager.clip(u.getName(), 100));
        ps.setString(3, JdbcHistoryManager.clip(u.getEmail().toLowerCase(), 150));
        ps.setString(4, JdbcHistoryManager.clip(u.getPassword(), 255));
        ps.setBoolean(5, u.isAdmin());
    }

    private static void bindItem(PreparedStatement ps, Item i) throws SQLException {
        ps.setString(1, JdbcHistoryManager.clip(i.getId(), 20));
        ps.setString(2, JdbcHistoryManager.clip(i.getOwnerId(), 20));
        ps.setString(3, JdbcHistoryManager.clip(i.getName(), 100));
        ps.setString(4, JdbcHistoryManager.clip(i.getCategory(), 50));
        ps.setString(5, i.getDescription() == null ? "" : i.getDescription());
        ps.setString(6, JdbcHistoryManager.clip(i.getLocation(), 100));
        ps.setDate(7, java.sql.Date.valueOf(i.getDate()));
        ps.setString(8, i.getType().name());
        ps.setString(9, i.getStatus().name());
    }

    private static void bindClaim(PreparedStatement ps, Claim c) throws SQLException {
        ps.setString(1, JdbcHistoryManager.clip(c.getId(), 20));
        ps.setString(2, JdbcHistoryManager.clip(c.getItemId(), 20));
        ps.setString(3, JdbcHistoryManager.clip(c.getClaimantId(), 20));
        ps.setString(4, c.getProof() == null ? "" : c.getProof());
        ps.setString(5, c.getStatus().name());
        ps.setTimestamp(6, Timestamp.valueOf(c.getSubmittedAt()));
    }

    /** Turns the current ResultSet row into an Item (typed getters). Throws IllegalArgumentException for unknown type/status. */
    private static Item mapItem(ResultSet rs) throws SQLException {
        Item item = new Item(rs.getString("item_id"), rs.getString("owner_id"), rs.getString("name"),
                rs.getString("category"), rs.getString("description"), rs.getString("location"),
                rs.getDate("item_date").toLocalDate(), Item.Type.valueOf(rs.getString("item_type")));
        item.setStatus(Item.Status.valueOf(rs.getString("status")));
        return item;
    }

    /** Escapes % _ and \ so that user text is matched literally inside LIKE. */
    static String escapeLike(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
