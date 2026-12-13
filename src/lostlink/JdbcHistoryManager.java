package lostlink;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MySQL connection manager and activity-history logger for LostLink.
 * The application's DataStore and .ser file remain its main storage; MySQL (via MySQL Connector/J) keeps
 * a mirror of users, items and claims (see JdbcRepository) and a separate history of what happened.
 *
 * Settings (property first, then environment variable, then default):
 *   lostlink.db.serverUrl / LOSTLINK_DB_SERVER_URL  (default jdbc:mysql://localhost:3306/)
 *   lostlink.db.name      / LOSTLINK_DB_NAME        (default lostlink_db)
 *   lostlink.db.user      / LOSTLINK_DB_USER        (default root)
 *   lostlink.db.password  / LOSTLINK_DB_PASSWORD    (default empty)
 */
public final class JdbcHistoryManager {
    private static final String DEFAULT_SERVER_URL = "jdbc:mysql://localhost:3306/";
    private static final String DEFAULT_DATABASE = "lostlink_db";
    private static final String DEFAULT_USER = "root";
    private static final String DEFAULT_PASSWORD = "";
    private static final String URL_OPTIONS = "?serverTimezone=UTC&connectTimeout=5000&socketTimeout=30000";
    private static final int LOGIN_TIMEOUT_SECONDS = 5;
    private static final int MYSQL_UNKNOWN_DATABASE = 1049;

    private static volatile boolean available;
    private static volatile Settings settings;
    /** True when a change could not be written to MySQL and a later full sync is needed. */
    private static final AtomicBoolean unsynced = new AtomicBoolean(false);

    private record Settings(String serverUrl, String database, String user, String password) {
        String databaseUrl() { return serverUrl + database + URL_OPTIONS; }
    }

    private JdbcHistoryManager() { }

    // =====================================================================
    // Connection management
    // =====================================================================

    /** True when the app was started with -Dlostlink.jdbc=true. */
    public static boolean isEnabled() {
        return Boolean.parseBoolean(System.getProperty("lostlink.jdbc", "false"));
    }
    /** True when MySQL is connected and ready. */
    public static boolean isAvailable() { return available; }
    public static boolean needsSync() { return unsynced.get(); }
    static void markUnsynced() { unsynced.set(true); }
    static void clearUnsynced() { unsynced.set(false); }

    /** Connects to MySQL, creates the database/tables if needed, and enables history logging. */
    public static boolean initialize() {
        if (!isEnabled()) {
            System.out.println("MySQL history is disabled. File storage remains active.");
            return false;
        }

        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
            String serverUrl = setting("LOSTLINK_DB_SERVER_URL", "lostlink.db.serverUrl", DEFAULT_SERVER_URL);
            if (!serverUrl.endsWith("/")) serverUrl += "/";
            String database = setting("LOSTLINK_DB_NAME", "lostlink.db.name", DEFAULT_DATABASE);
            String user = setting("LOSTLINK_DB_USER", "lostlink.db.user", DEFAULT_USER);
            String password = setting("LOSTLINK_DB_PASSWORD", "lostlink.db.password", DEFAULT_PASSWORD);

            // Database names cannot be supplied as SQL parameters, so validate the identifier.
            if (!database.matches("[A-Za-z0-9_]+")) {
                throw new SQLException("Database name may contain only letters, numbers and underscores.");
            }
            Settings candidate = new Settings(serverUrl, database, user, password);
            DriverManager.setLoginTimeout(LOGIN_TIMEOUT_SECONDS);

            Connection connection;
            try {
                connection = DriverManager.getConnection(candidate.databaseUrl(), user, password);
            } catch (SQLException e) {
                if (e.getErrorCode() != MYSQL_UNKNOWN_DATABASE) throw e;
                // First run: the database does not exist yet, so create it and connect again.
                try (Connection serverConnection = DriverManager.getConnection(serverUrl + URL_OPTIONS, user, password);
                     Statement statement = serverConnection.createStatement()) {
                    statement.executeUpdate("CREATE DATABASE IF NOT EXISTS `" + database + "` CHARACTER SET utf8mb4");
                }
                connection = DriverManager.getConnection(candidate.databaseUrl(), user, password);
            }
            try (Connection c = connection; Statement statement = c.createStatement()) {
                String sql = "CREATE TABLE IF NOT EXISTS activity_history ("
                        + "history_id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                        + "event_type VARCHAR(40) NOT NULL, "
                        + "record_id VARCHAR(30) NOT NULL, "
                        + "description TEXT NOT NULL, "
                        + "event_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)";
                statement.executeUpdate(sql);
                JdbcRepository.createSchema(c);
            }

            settings = candidate;
            available = true;
            System.out.println("MySQL connected. Activity history is enabled (database: " + database + ").");
            return true;
        } catch (ClassNotFoundException e) {
            available = false;
            System.out.println("MySQL Connector/J was not found. Add its JAR to the lib folder (see README). File storage will continue.");
        } catch (SQLException e) {
            available = false;
            System.out.println("MySQL history could not connect: " + describe(e));
            System.out.println("File storage will continue; check that MySQL is running and credentials are correct.");
        }
        return false;
    }

    /**
     * Opens a new connection. Short network problems are retried once. Callers must close the connection
     * (use try-with-resources).
     */
    static Connection openConnection() throws SQLException {
        Settings s = settings;
        if (s == null) throw new SQLException("MySQL is not connected.", "08003");
        SQLException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return DriverManager.getConnection(s.databaseUrl(), s.user(), s.password());
            } catch (SQLException e) {
                last = e;
                if (attempt == 2 || !isConnectionProblem(e)) throw e;
                try { Thread.sleep(300); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw e; }
            }
        }
        throw last;
    }

    private static boolean isConnectionProblem(SQLException e) {
        String state = e.getSQLState();
        return e instanceof SQLTransientConnectionException || e instanceof SQLRecoverableException
                || (state != null && state.startsWith("08"));
    }

    /** Turns a technical SQLException into a message a student can act on. */
    public static String describe(SQLException e) {
        String reason;
        switch (e.getErrorCode()) {
            case 1045 -> reason = "Access denied - check the MySQL user name and password";
            case 1049 -> reason = "The database does not exist";
            case 1146 -> reason = "A table is missing - restart the app so the tables are created";
            case 1062 -> reason = "A record with the same unique value already exists";
            case 1452 -> reason = "A related record is missing in MySQL (a full sync will fix this)";
            case 1451 -> reason = "The record is still used by another record";
            case 1406, 1264 -> reason = "A value is too long or out of range for its column";
            default -> {
                String state = e.getSQLState();
                reason = state != null && state.startsWith("08")
                        ? "Cannot reach the MySQL server - is it running?"
                        : String.valueOf(e.getMessage());
            }
        }
        return reason + " [SQLState=" + e.getSQLState() + ", code=" + e.getErrorCode() + "]";
    }

    /** Prints a message and returns false when MySQL cannot be used right now. */
    static boolean requireAvailable() {
        if (available) return true;
        System.out.println(isEnabled()
                ? "MySQL is not connected. Check that MySQL is running, then use 'Reconnect to MySQL' in the Database tools."
                : "MySQL is disabled. Start the app with -Dlostlink.jdbc=true (run-unix.sh / run-windows.bat do this).");
        return false;
    }

    // =====================================================================
    // Activity history
    // =====================================================================

    /** Adds one event to MySQL history using a PreparedStatement. */
    public static void recordEvent(String eventType, String recordId, String description) {
        if (!available) return;

        String sql = "INSERT INTO activity_history (event_type, record_id, description) VALUES (?, ?, ?)";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, clip(eventType, 40));
            statement.setString(2, clip(recordId, 30));
            statement.setString(3, description == null ? "" : description);
            statement.executeUpdate();
        } catch (SQLException e) {
            System.out.println("Warning: could not write MySQL history: " + describe(e));
        }
    }

    /** Reads and displays the latest saved history using ResultSet and typed getters. */
    public static void showHistory() {
        showHistory(null, 200);
    }

    /** Shows the newest history rows, optionally only one event type (for example CLAIM_APPROVED). */
    public static void showHistory(String eventType, int limit) {
        if (!requireAvailable()) return;

        String filter = eventType == null ? "" : eventType.trim().toUpperCase();
        String sql = "SELECT history_id, event_type, record_id, description, event_time "
                + "FROM activity_history WHERE (? = '' OR event_type = ?) ORDER BY history_id DESC LIMIT ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, filter);
            statement.setString(2, filter);
            statement.setInt(3, Math.max(1, limit));
            try (ResultSet resultSet = statement.executeQuery()) {
                System.out.println("\n--- LOSTLINK MYSQL ACTIVITY HISTORY (latest " + Math.max(1, limit)
                        + (filter.isEmpty() ? "" : ", type " + filter) + ") ---");
                boolean found = false;
                while (resultSet.next()) {
                    found = true;
                    long historyId = resultSet.getLong("history_id");
                    String type = resultSet.getString("event_type");
                    String recordId = resultSet.getString("record_id");
                    String description = resultSet.getString("description");
                    Timestamp eventTime = resultSet.getTimestamp("event_time");
                    System.out.printf("#%d | %s | %s | %s | %s%n", historyId, type, recordId, description, eventTime);
                }
                if (!found) System.out.println("No history has been recorded yet.");
            }
        } catch (SQLException e) {
            System.out.println("Could not read MySQL history: " + describe(e));
        }
    }

    /** Number of history rows, or -1 if it cannot be read. */
    public static long countEvents() {
        if (!available) return -1;
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM activity_history");
             ResultSet rs = statement.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (SQLException e) {
            System.out.println("Could not count MySQL history: " + describe(e));
            return -1;
        }
    }

    /** Deletes history rows older than the given number of days. Returns the number of deleted rows, or -1 on error. */
    public static int purgeHistoryOlderThan(int days) {
        if (!requireAvailable()) return -1;
        if (days < 1) { System.out.println("Days must be at least 1."); return -1; }
        String sql = "DELETE FROM activity_history WHERE event_time < ?";
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.valueOf(LocalDateTime.now().minusDays(days)));
            return statement.executeUpdate();
        } catch (SQLException e) {
            System.out.println("Could not delete old history: " + describe(e));
            return -1;
        }
    }

    // =====================================================================
    // helpers
    // =====================================================================

    static String clip(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String setting(String environmentName, String propertyName, String defaultValue) {
        String value = System.getProperty(propertyName);
        if (value == null || value.isBlank()) value = System.getenv(environmentName);
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
