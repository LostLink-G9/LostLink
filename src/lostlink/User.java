package lostlink;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class User implements Serializable {
    private static final long serialVersionUID = 1L;
    /** Every stored password hash starts with this marker. Older saved files hold plain text instead. */
    public static final String HASH_PREFIX = "pbkdf2$";
    private static final int ITERATIONS = 65_536;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String id, name, email;
    private volatile String password;   // PBKDF2 hash (or legacy plain text from older save files)
    private final boolean admin;

    /** The password may be plain text (it is hashed here) or an already hashed value (kept as it is). */
    public User(String id, String name, String email, String password, boolean admin) {
        this.id = id; this.name = name; this.email = email;
        this.password = isHashed(password) ? password : hash(password);
        this.admin = admin;
    }
    public String getId() { return id; }
    public String getName() { return name; }
    public String getEmail() { return email; }
    /** Returns the stored (hashed) password value; never the plain text. */
    public String getPassword() { return password; }
    public boolean isAdmin() { return admin; }

    /** Checks a typed password against the stored hash. Old plain-text accounts are still accepted. */
    public boolean checkPassword(String plain) {
        if (plain == null) return false;
        String stored = password;
        if (!isHashed(stored)) {
            return MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8), plain.getBytes(StandardCharsets.UTF_8));
        }
        try {
            String[] parts = stored.split("\\$");
            int iterations = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expected = Base64.getDecoder().decode(parts[3]);
            return MessageDigest.isEqual(expected, pbkdf2(plain, salt, iterations, expected.length * 8));
        } catch (RuntimeException e) {
            return false;   // damaged hash value
        }
    }
    /** True when this account still stores a plain-text password from an older version of LostLink. */
    public boolean usesLegacyPassword() { return !isHashed(password); }
    /** Replaces the password with a freshly salted hash of the given plain-text password. */
    public void setPassword(String plain) { this.password = hash(plain); }

    public static boolean isHashed(String value) { return value != null && value.startsWith(HASH_PREFIX); }

    private static String hash(String plain) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] hash = pbkdf2(plain, salt, ITERATIONS, 256);
        return HASH_PREFIX + ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
                + "$" + Base64.getEncoder().encodeToString(hash);
    }
    private static byte[] pbkdf2(String plain, byte[] salt, int iterations, int bits) {
        try {
            PBEKeySpec spec = new PBEKeySpec(plain.toCharArray(), salt, iterations, bits);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Password hashing is not available: " + e.getMessage(), e);
        }
    }
    @Override public String toString() { return id + " | " + name + " | " + email; }
}
