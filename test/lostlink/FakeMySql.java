package lostlink;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.*;
import java.util.logging.Logger;

/**
 * TEST-ONLY in-memory simulation of the MySQL server used by LostLink's SQL.
 * It understands exactly the statements JdbcRepository / JdbcHistoryManager send (matched by their SQL constants)
 * and behaves like MySQL for them: primary keys, UNIQUE email, FOREIGN KEYs, ON DELETE CASCADE, upsert,
 * transactions (commit / rollback) and error codes (1062, 1452, communications failure).
 *
 * LIMITS: it cannot check that SQL text is valid MySQL syntax. That can only be proven against a real MySQL server.
 */
public final class FakeMySql {
    private FakeMySql() { }

    // ---------------------------------------------------------------- state
    static Map<String, Map<String, Map<String, Object>>> tables = new HashMap<>();
    static final List<String> sqlLog = new ArrayList<>();
    static final List<List<Object>> paramLog = new ArrayList<>();
    static int commits, rollbacks, connectionsOpened;
    /** If the SQL text contains this, executing it throws a connection error (SQLState 08S01). */
    static volatile String failOnSql;
    /** The next N connection attempts fail with a communications error. */
    static volatile int failConnectTimes;
    static volatile boolean failConnectAlways;
    /** The database 'missing_db' does not exist until a CREATE DATABASE statement has run (like a first start). */
    static volatile boolean databaseCreated;

    static final Map<String, String[]> COLUMNS = new LinkedHashMap<>();
    static {
        COLUMNS.put("users", new String[] {"user_id", "name", "email", "password_hash", "is_admin", "created_at"});
        COLUMNS.put("items", new String[] {"item_id", "owner_id", "name", "category", "description", "location", "item_date", "item_type", "status", "updated_at"});
        COLUMNS.put("claims", new String[] {"claim_id", "item_id", "claimant_id", "proof", "status", "submitted_at"});
        COLUMNS.put("activity_history", new String[] {"history_id", "event_type", "record_id", "description", "event_time"});
        reset();
    }

    public static synchronized void reset() {
        tables = new HashMap<>();
        for (String t : COLUMNS.keySet()) tables.put(t, new TreeMap<>());
        sqlLog.clear(); paramLog.clear();
        commits = 0; rollbacks = 0; connectionsOpened = 0;
        failOnSql = null; failConnectTimes = 0; failConnectAlways = false; databaseCreated = false;
        historySeq = 0;
    }
    static long historySeq;

    static int count(String table) { return tables.get(table).size(); }
    static Map<String, Object> row(String table, String key) { return tables.get(table).get(key); }

    // ---------------------------------------------------------------- driver
    public static class FakeDriver implements Driver {
        static { try { DriverManager.registerDriver(new FakeDriver()); } catch (SQLException e) { throw new ExceptionInInitializerError(e); } }
        @Override public Connection connect(String url, java.util.Properties info) throws SQLException {
            if (!acceptsURL(url)) return null;
            synchronized (FakeMySql.class) {
                if (failConnectAlways || failConnectTimes > 0) {
                    if (failConnectTimes > 0) failConnectTimes--;
                    throw new SQLTransientConnectionException("Communications link failure (simulated)", "08S01", 0);
                }
                String user = info == null ? null : info.getProperty("user");
                if ("wrong".equals(user)) throw new SQLException("Access denied for user 'wrong' (simulated)", "28000", 1045);
                if (url.contains("/missing_db") && !databaseCreated) throw new SQLSyntaxErrorException("Unknown database 'missing_db' (simulated)", "42000", 1049);
                connectionsOpened++;
            }
            return newConnection(url, user(info));
        }
        private static String user(java.util.Properties p) { return p == null ? "" : String.valueOf(p.getProperty("user")); }
        @Override public boolean acceptsURL(String url) { return url != null && url.startsWith("jdbc:mysql:"); }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, java.util.Properties info) { return new DriverPropertyInfo[0]; }
        @Override public int getMajorVersion() { return 8; }
        @Override public int getMinorVersion() { return 0; }
        @Override public boolean jdbcCompliant() { return false; }
        @Override public Logger getParentLogger() { return Logger.getGlobal(); }
    }

    // ---------------------------------------------------------------- connection
    private static Connection newConnection(String url, String user) {
        final boolean[] autoCommit = { true };
        final Map<String, Map<String, Map<String, Object>>>[] snapshot = new Map[1];
        final boolean[] closed = { false };
        InvocationHandler h = (proxy, m, a) -> {
            switch (m.getName()) {
                case "setAutoCommit" -> {
                    autoCommit[0] = (Boolean) a[0];
                    if (!autoCommit[0]) snapshot[0] = deepCopy(tables);
                    return null;
                }
                case "getAutoCommit" -> { return autoCommit[0]; }
                case "commit" -> { snapshot[0] = null; commits++; return null; }
                case "rollback" -> {
                    if (snapshot[0] != null) { tables = snapshot[0]; snapshot[0] = null; }
                    rollbacks++;
                    return null;
                }
                case "close" -> {
                    // like a real driver: closing with an open transaction rolls it back
                    if (snapshot[0] != null) { tables = snapshot[0]; snapshot[0] = null; }
                    closed[0] = true;
                    return null;
                }
                case "isClosed" -> { return closed[0]; }
                case "createStatement", "prepareStatement" -> {
                    return newStatement(a != null && a.length > 0 && a[0] instanceof String s ? s : null);
                }
                case "getMetaData" -> { return newDbMeta(url, user); }
                case "toString" -> { return "FakeMySqlConnection"; }
                case "hashCode" -> { return System.identityHashCode(proxy); }
                case "equals" -> { return proxy == a[0]; }
                default -> throw new SQLFeatureNotSupportedException("Connection." + m.getName());
            }
        };
        return (Connection) Proxy.newProxyInstance(FakeMySql.class.getClassLoader(), new Class<?>[] {Connection.class}, h);
    }

    private static Map<String, Map<String, Map<String, Object>>> deepCopy(Map<String, Map<String, Map<String, Object>>> src) {
        Map<String, Map<String, Map<String, Object>>> copy = new HashMap<>();
        for (var t : src.entrySet()) {
            Map<String, Map<String, Object>> rows = new TreeMap<>();
            for (var r : t.getValue().entrySet()) rows.put(r.getKey(), new LinkedHashMap<>(r.getValue()));
            copy.put(t.getKey(), rows);
        }
        return copy;
    }

    private static DatabaseMetaData newDbMeta(String url, String user) {
        InvocationHandler h = (p, m, a) -> switch (m.getName()) {
            case "getDatabaseProductName" -> "MySQL (simulated for tests)";
            case "getDatabaseProductVersion" -> "8.0.0-simulated";
            case "getDriverName" -> "FakeMySql test driver";
            case "getDriverVersion" -> "0.0-test";
            case "getURL" -> url;
            case "getUserName" -> user;
            default -> throw new SQLFeatureNotSupportedException("DatabaseMetaData." + m.getName());
        };
        return (DatabaseMetaData) Proxy.newProxyInstance(FakeMySql.class.getClassLoader(), new Class<?>[] {DatabaseMetaData.class}, h);
    }

    // ---------------------------------------------------------------- statements
    private static Object newStatement(String presetSql) {
        final String[] sql = { presetSql };
        final Map<Integer, Object> params = new TreeMap<>();
        final List<List<Object>> batch = new ArrayList<>();
        InvocationHandler h = (proxy, m, a) -> {
            String name = m.getName();
            if (name.startsWith("set") && a != null && a.length >= 2 && a[0] instanceof Integer) { params.put((Integer) a[0], a[1]); return null; }
            switch (name) {
                case "addBatch" -> {
                    if (a == null || a.length == 0) { batch.add(new ArrayList<>(params.values())); params.clear(); }
                    return null;
                }
                case "executeBatch" -> {
                    int[] counts = new int[batch.size()];
                    for (int i = 0; i < counts.length; i++) counts[i] = (Integer) execute(sql[0], batch.get(i));
                    batch.clear();
                    return counts;
                }
                case "executeUpdate" -> {
                    String s = a != null && a.length > 0 ? (String) a[0] : sql[0];
                    Object r = execute(s, new ArrayList<>(params.values()));
                    return r instanceof Integer i ? i : 0;
                }
                case "executeQuery" -> {
                    String s = a != null && a.length > 0 ? (String) a[0] : sql[0];
                    Object r = execute(s, new ArrayList<>(params.values()));
                    if (!(r instanceof ResultData rd)) throw new SQLException("Not a query: " + s);
                    return newResultSet(rd);
                }
                case "close" -> { return null; }
                case "clearParameters" -> { params.clear(); return null; }
                case "toString" -> { return "FakeStatement"; }
                case "hashCode" -> { return System.identityHashCode(proxy); }
                case "equals" -> { return proxy == a[0]; }
                default -> throw new SQLFeatureNotSupportedException("Statement." + name);
            }
        };
        return Proxy.newProxyInstance(FakeMySql.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, h);
    }

    record ResultData(List<String> columns, List<Map<String, Object>> rows) { }

    private static SQLException connectionLost() {
        return new SQLNonTransientConnectionException("Communications link failure (simulated)", "08S01", 0);
    }

    /** The "server": runs one statement. Returns Integer (rows changed) or ResultData. */
    private static synchronized Object execute(String sql, List<Object> p) throws SQLException {
        sqlLog.add(sql); paramLog.add(new ArrayList<>(p));
        if (failOnSql != null && sql.contains(failOnSql)) throw connectionLost();
        String s = sql.trim();

        if (s.startsWith("CREATE DATABASE")) { databaseCreated = true; return 0; }
        if (s.startsWith("CREATE TABLE")) return 0;

        if (s.equals(JdbcRepository.UPSERT_USER)) {
            String id = (String) p.get(0), email = ((String) p.get(2)).toLowerCase();
            for (var u : tables.get("users").values())
                if (!u.get("user_id").equals(id) && ((String) u.get("email")).equalsIgnoreCase(email))
                    throw new SQLIntegrityConstraintViolationException("Duplicate entry '" + email + "' for key 'uq_users_email'", "23000", 1062);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("user_id", id); r.put("name", p.get(1)); r.put("email", email); r.put("password_hash", p.get(3)); r.put("is_admin", p.get(4));
            tables.get("users").put(id, r);
            return 1;
        }
        if (s.equals(JdbcRepository.UPSERT_ITEM)) {
            String id = (String) p.get(0);
            if (!tables.get("users").containsKey((String) p.get(1)))
                throw new SQLIntegrityConstraintViolationException("Cannot add or update a child row: a foreign key constraint fails (fk_items_owner)", "23000", 1452);
            checkLength((String) p.get(2), 100); checkLength((String) p.get(3), 50); checkLength((String) p.get(5), 100);
            Map<String, Object> r = new LinkedHashMap<>();
            String[] cols = {"item_id", "owner_id", "name", "category", "description", "location", "item_date", "item_type", "status"};
            for (int i = 0; i < cols.length; i++) r.put(cols[i], p.get(i));
            tables.get("items").put(id, r);
            return 1;
        }
        if (s.equals(JdbcRepository.UPSERT_CLAIM)) {
            String id = (String) p.get(0);
            if (!tables.get("items").containsKey((String) p.get(1)) || !tables.get("users").containsKey((String) p.get(2)))
                throw new SQLIntegrityConstraintViolationException("Cannot add or update a child row: a foreign key constraint fails (claims)", "23000", 1452);
            Map<String, Object> r = new LinkedHashMap<>();
            String[] cols = {"claim_id", "item_id", "claimant_id", "proof", "status", "submitted_at"};
            for (int i = 0; i < cols.length; i++) r.put(cols[i], p.get(i));
            tables.get("claims").put(id, r);
            return 1;
        }
        if (s.equals(JdbcRepository.UPDATE_ITEM_STATUS)) {
            Map<String, Object> r = tables.get("items").get((String) p.get(1));
            if (r == null) return 0;
            r.put("status", p.get(0));
            return 1;
        }
        if (s.equals(JdbcRepository.DELETE_ITEM)) {
            String id = (String) p.get(0);
            if (tables.get("items").remove(id) == null) return 0;
            tables.get("claims").values().removeIf(c -> c.get("item_id").equals(id));   // ON DELETE CASCADE
            return 1;
        }
        if (s.equals(JdbcRepository.SELECT_USERS)) return select("users", null);
        if (s.equals(JdbcRepository.SELECT_ITEMS)) return select("items", null);
        if (s.equals(JdbcRepository.SELECT_CLAIMS)) return select("claims", null);
        if (s.equals(JdbcRepository.SELECT_ITEM_BY_ID)) return select("items", r -> r.get("item_id").equals(p.get(0)));
        if (s.equals(JdbcRepository.SEARCH_ITEMS)) {
            String kw = (String) p.get(0), pattern = (String) p.get(1), status = (String) p.get(4), type = (String) p.get(6);
            int limit = (Integer) p.get(8);
            ResultData all = select("items", r ->
                    (kw.isEmpty() || like(lower(r.get("name")), pattern) || like(lower(r.get("category")), pattern) || like(lower(r.get("location")), pattern))
                    && (status.isEmpty() || status.equals(r.get("status")))
                    && (type.isEmpty() || type.equals(r.get("item_type"))));
            List<Map<String, Object>> sorted = new ArrayList<>(all.rows());
            sorted.sort(Comparator.<Map<String, Object>, java.sql.Date>comparing(r -> (java.sql.Date) r.get("item_date")).reversed()
                    .thenComparing(r -> (String) r.get("item_id")));
            return new ResultData(all.columns(), sorted.subList(0, Math.min(limit, sorted.size())));
        }
        if (s.equals(JdbcRepository.COUNT_BY_STATUS)) {
            Map<String, Integer> counts = new TreeMap<>();
            for (var r : tables.get("items").values()) counts.merge((String) r.get("status"), 1, Integer::sum);
            List<Map<String, Object>> rows = new ArrayList<>();
            counts.forEach((k, v) -> { Map<String, Object> r = new LinkedHashMap<>(); r.put("status", k); r.put("total", v); rows.add(r); });
            return new ResultData(List.of("status", "total"), rows);
        }
        if (s.equals(JdbcRepository.COUNT_USERS)) return scalar(count("users"));
        if (s.equals(JdbcRepository.COUNT_ITEMS)) return scalar(count("items"));
        if (s.equals(JdbcRepository.COUNT_CLAIMS)) return scalar(count("claims"));
        if (s.equals("SELECT COUNT(*) FROM activity_history")) return scalar(count("activity_history"));
        if (s.startsWith("SELECT * FROM ") && s.endsWith(" LIMIT 0")) {
            String table = s.substring("SELECT * FROM ".length(), s.length() - " LIMIT 0".length());
            if (!COLUMNS.containsKey(table)) throw new SQLSyntaxErrorException("Table '" + table + "' doesn't exist", "42S02", 1146);
            return new ResultData(Arrays.asList(COLUMNS.get(table)), List.of());
        }
        if (s.startsWith("INSERT INTO activity_history")) {
            if (((String) p.get(0)).length() > 40 || ((String) p.get(1)).length() > 30) throw new SQLException("Data too long", "22001", 1406);
            Map<String, Object> r = new LinkedHashMap<>();
            long id = ++historySeq;
            r.put("history_id", id); r.put("event_type", p.get(0)); r.put("record_id", p.get(1)); r.put("description", p.get(2));
            r.put("event_time", new Timestamp(System.currentTimeMillis()));
            tables.get("activity_history").put(String.format("%010d", id), r);
            return 1;
        }
        if (s.startsWith("SELECT history_id")) {
            String filter = (String) p.get(0); int limit = (Integer) p.get(2);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (var r : tables.get("activity_history").values())
                if (filter.isEmpty() || filter.equals(r.get("event_type"))) rows.add(r);
            Collections.reverse(rows);
            return new ResultData(Arrays.asList(COLUMNS.get("activity_history")), rows.subList(0, Math.min(limit, rows.size())));
        }
        if (s.startsWith("DELETE FROM activity_history")) {
            Timestamp cutoff = (Timestamp) p.get(0);
            int before = count("activity_history");
            tables.get("activity_history").values().removeIf(r -> ((Timestamp) r.get("event_time")).before(cutoff));
            return before - count("activity_history");
        }
        throw new SQLSyntaxErrorException("FakeMySql does not understand: " + s, "42000", 1064);
    }

    private static void checkLength(String v, int max) throws SQLException {
        if (v != null && v.length() > max) throw new SQLException("Data too long for column (simulated)", "22001", 1406);
    }
    private static String lower(Object o) { return String.valueOf(o).toLowerCase(); }
    private static ResultData scalar(long n) {
        Map<String, Object> r = new LinkedHashMap<>(); r.put("COUNT(*)", n);
        return new ResultData(List.of("COUNT(*)"), List.of(r));
    }
    private static ResultData select(String table, java.util.function.Predicate<Map<String, Object>> filter) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var r : tables.get(table).values()) if (filter == null || filter.test(r)) rows.add(new LinkedHashMap<>(r));
        return new ResultData(Arrays.asList(COLUMNS.get(table)), rows);
    }

    /** MySQL LIKE with backslash as the escape character. */
    static boolean like(String value, String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\' && i + 1 < pattern.length()) regex.append(java.util.regex.Pattern.quote(String.valueOf(pattern.charAt(++i))));
            else if (c == '%') regex.append(".*");
            else if (c == '_') regex.append('.');
            else regex.append(java.util.regex.Pattern.quote(String.valueOf(c)));
        }
        return java.util.regex.Pattern.compile(regex.toString(), java.util.regex.Pattern.DOTALL).matcher(value).matches();
    }

    // ---------------------------------------------------------------- result sets
    private static ResultSet newResultSet(ResultData data) {
        final int[] cursor = { -1 };
        final boolean[] wasNull = { false };
        InvocationHandler h = (proxy, m, a) -> {
            String name = m.getName();
            switch (name) {
                case "next" -> { cursor[0]++; return cursor[0] < data.rows().size(); }
                case "close" -> { return null; }
                case "wasNull" -> { return wasNull[0]; }
                case "getMetaData" -> { return newRsMeta(data); }
                case "toString" -> { return "FakeResultSet"; }
                case "hashCode" -> { return System.identityHashCode(proxy); }
                case "equals" -> { return proxy == a[0]; }
                default -> { }
            }
            if (name.startsWith("get") && a != null && a.length == 1) {
                String col = a[0] instanceof Integer i ? data.columns().get(i - 1) : (String) a[0];
                if (!data.columns().contains(col)) throw new SQLException("Column '" + col + "' not found (simulated)", "S1002", 0);
                Object v = data.rows().get(cursor[0]).get(col);
                wasNull[0] = v == null;
                return switch (name) {
                    case "getString" -> v == null ? null : v.toString();
                    case "getLong" -> v == null ? 0L : ((Number) v).longValue();
                    case "getInt" -> v == null ? 0 : ((Number) v).intValue();
                    case "getBoolean" -> v != null && ((Boolean) v);
                    case "getDate" -> (java.sql.Date) v;
                    case "getTimestamp" -> (Timestamp) v;
                    case "getObject" -> v;
                    default -> throw new SQLFeatureNotSupportedException("ResultSet." + name);
                };
            }
            throw new SQLFeatureNotSupportedException("ResultSet." + name);
        };
        return (ResultSet) Proxy.newProxyInstance(FakeMySql.class.getClassLoader(), new Class<?>[] {ResultSet.class}, h);
    }

    private static ResultSetMetaData newRsMeta(ResultData data) {
        InvocationHandler h = (p, m, a) -> switch (m.getName()) {
            case "getColumnCount" -> data.columns().size();
            case "getColumnName", "getColumnLabel" -> data.columns().get((Integer) a[0] - 1);
            case "getColumnTypeName" -> "VARCHAR";
            default -> throw new SQLFeatureNotSupportedException("ResultSetMetaData." + m.getName());
        };
        return (ResultSetMetaData) Proxy.newProxyInstance(FakeMySql.class.getClassLoader(), new Class<?>[] {ResultSetMetaData.class}, h);
    }
}
