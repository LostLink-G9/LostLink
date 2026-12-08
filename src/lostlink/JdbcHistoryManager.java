package lostlink;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;

/**
 * Optional MySQL activity-history logger for LostLink.
 * The application's existing DataStore and .ser file remain its main storage.
 * MySQL keeps a separate history of registrations, item reports and claim actions.
 */
public final class JdbcHistoryManager {
    private static final String DEFAULT_SERVER_URL = "jdbc:mysql://localhost:3306/";
    private static final String DEFAULT_DATABASE = "lostlink_db";
    private static final String DEFAULT_USER = "root";
    private static final String DEFAULT_PASSWORD = "";
    private static volatile boolean available;

    private JdbcHistoryManager() { }

    /** Connects to MySQL, creates the database/table if needed, and enables history logging. */
    public static boolean initialize() {
        if (!Boolean.parseBoolean(System.getProperty("lostlink.jdbc", "false"))) {
            System.out.println("MySQL history is disabled. File storage remains active.");
            return false;
        }

        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
            String serverUrl = setting("LOSTLINK_DB_SERVER_URL", "lostlink.db.serverUrl", DEFAULT_SERVER_URL);
            String database = setting("LOSTLINK_DB_NAME", "lostlink.db.name", DEFAULT_DATABASE);
            String user = setting("LOSTLINK_DB_USER", "lostlink.db.user", DEFAULT_USER);
            String password = setting("LOSTLINK_DB_PASSWORD", "lostlink.db.password", DEFAULT_PASSWORD);

            // Database names cannot be supplied as SQL parameters, so validate the identifier.
            if (!database.matches("[A-Za-z0-9_]+")) {
                throw new SQLException("Database name may contain only letters, numbers and underscores.");
            }

            try (Connection serverConnection = DriverManager.getConnection(serverUrl, user, password);
                 Statement statement = serverConnection.createStatement()) {
                statement.executeUpdate("CREATE DATABASE IF NOT EXISTS `" + database + "`");
            }

            String databaseUrl = serverUrl + database + "?serverTimezone=UTC";
            try (Connection connection = DriverManager.getConnection(databaseUrl, user, password);
                 Statement statement = connection.createStatement()) {
                String sql = "CREATE TABLE IF NOT EXISTS activity_history ("
                        + "history_id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                        + "event_type VARCHAR(40) NOT NULL, "
                        + "record_id VARCHAR(30) NOT NULL, "
                        + "description TEXT NOT NULL, "
                        + "event_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)";
                statement.executeUpdate(sql);
            }

            available = true;
            System.out.println("MySQL connected. Activity history is enabled (database: " + database + ").");
            return true;
        } catch (ClassNotFoundException e) {
            available = false;
            System.out.println("MySQL Connector/J was not found. Add its JAR to the lib folder. File storage will continue.");
        } catch (SQLException e) {
            available = false;
            System.out.println("MySQL history could not connect: " + e.getMessage());
            System.out.println("File storage will continue; check that MySQL is running and credentials are correct.");
        }
        return false;
    }

    /** Adds one event to MySQL history using a PreparedStatement. */
    public static void recordEvent(String eventType, String recordId, String description) {
        if (!available) return;

        String sql = "INSERT INTO activity_history (event_type, record_id, description) VALUES (?, ?, ?)";
        try (Connection connection = getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, eventType);
            statement.setString(2, recordId);
            statement.setString(3, description);
            statement.executeUpdate();
        } catch (SQLException e) {
            System.out.println("Warning: could not write MySQL history: " + e.getMessage());
        }
    }

    /** Reads and displays saved history using ResultSet and typed getters. */
    public static void showHistory() {
        if (!available) {
            System.out.println("MySQL history is unavailable. Start the app with JDBC enabled and check the database connection.");
            return;
        }

        String sql = "SELECT history_id, event_type, record_id, description, event_time "
                + "FROM activity_history ORDER BY history_id DESC";
        try (Connection connection = getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            System.out.println("\n--- LOSTLINK MYSQL ACTIVITY HISTORY ---");
            boolean found = false;
            while (resultSet.next()) {
                found = true;
                long historyId = resultSet.getLong("history_id");
                String eventType = resultSet.getString("event_type");
                String recordId = resultSet.getString("record_id");
                String description = resultSet.getString("description");
                Timestamp eventTime = resultSet.getTimestamp("event_time");
                System.out.printf("#%d | %s | %s | %s | %s%n",
                        historyId, eventType, recordId, description, eventTime);
            }
            if (!found) System.out.println("No history has been recorded yet.");
        } catch (SQLException e) {
            System.out.println("Could not read MySQL history: " + e.getMessage());
        }
    }

    private static Connection getConnection() throws SQLException {
        String serverUrl = setting("LOSTLINK_DB_SERVER_URL", "lostlink.db.serverUrl", DEFAULT_SERVER_URL);
        String database = setting("LOSTLINK_DB_NAME", "lostlink.db.name", DEFAULT_DATABASE);
        String user = setting("LOSTLINK_DB_USER", "lostlink.db.user", DEFAULT_USER);
        String password = setting("LOSTLINK_DB_PASSWORD", "lostlink.db.password", DEFAULT_PASSWORD);
        return DriverManager.getConnection(serverUrl + database + "?serverTimezone=UTC", user, password);
    }

    private static String setting(String environmentName, String propertyName, String defaultValue) {
        String value = System.getProperty(propertyName);
        if (value == null || value.isBlank()) value = System.getenv(environmentName);
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
