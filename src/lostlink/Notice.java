package lostlink;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** A personal message kept for one user (match found, claim approved, and so on). */
public class Notice implements Serializable {
    private static final long serialVersionUID = 1L;
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final String userId, message;
    private final LocalDateTime createdAt;
    private volatile boolean read;

    public Notice(String userId, String message) {
        this.userId = userId; this.message = message; this.createdAt = LocalDateTime.now();
    }
    public String getUserId() { return userId; }
    public String getMessage() { return message; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public boolean isRead() { return read; }
    public void markRead() { read = true; }
    @Override public String toString() {
        return (read ? "  " : "* ") + createdAt.format(FORMAT) + " | " + message;
    }
}
