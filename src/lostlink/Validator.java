package lostlink;

import java.time.LocalDate;
import java.util.regex.Pattern;

/** Input checks used by the menus and by the CSV import. Every method throws IllegalArgumentException with a readable message. */
public final class Validator {
    public static final LocalDate EARLIEST_DATE = LocalDate.of(2000, 1, 1);
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,}$");
    private static final Pattern RECORD_ID = Pattern.compile("^[A-Za-z0-9_-]{1,20}$");

    private Validator() { }

    /** Trims, turns line breaks/tabs into spaces, collapses repeated spaces and checks the length. */
    public static String text(String field, String value, int min, int max) {
        String clean = value == null ? "" : value.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        if (clean.length() < min || clean.length() > max) {
            throw new IllegalArgumentException(min == 0
                    ? field + " can be at most " + max + " characters."
                    : field + " must be between " + min + " and " + max + " characters.");
        }
        return clean;
    }
    public static String email(String value) {
        String email = value == null ? "" : value.trim().toLowerCase();
        if (email.length() > 150 || !EMAIL.matcher(email).matches()) throw new IllegalArgumentException("Enter a valid email.");
        return email;
    }
    public static String password(String value) {
        if (value == null || value.length() < 4) throw new IllegalArgumentException("Password must contain at least 4 characters.");
        if (value.length() > 100) throw new IllegalArgumentException("Password can be at most 100 characters.");
        if (value.startsWith(User.HASH_PREFIX)) throw new IllegalArgumentException("Choose a different password.");
        return value;
    }
    /** A report date cannot be in the future and cannot be absurdly old. */
    public static LocalDate reportDate(LocalDate date) {
        if (date.isAfter(LocalDate.now())) throw new IllegalArgumentException("The date cannot be in the future.");
        if (date.isBefore(EARLIEST_DATE)) throw new IllegalArgumentException("The date cannot be before " + EARLIEST_DATE + ".");
        return date;
    }
    public static String recordId(String field, String value) {
        String id = value == null ? "" : value.trim().toUpperCase();
        if (!RECORD_ID.matcher(id).matches()) throw new IllegalArgumentException(field + " may contain only letters, digits, - and _ (max 20).");
        return id;
    }
}
