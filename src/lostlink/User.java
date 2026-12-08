package lostlink;

import java.io.Serializable;

public class User implements Serializable {
    private static final long serialVersionUID = 1L;
    private final String id, name, email, password;
    private final boolean admin;

    public User(String id, String name, String email, String password, boolean admin) {
        this.id = id; this.name = name; this.email = email;
        this.password = password; this.admin = admin;
    }
    public String getId() { return id; }
    public String getName() { return name; }
    public String getEmail() { return email; }
    public String getPassword() { return password; }
    public boolean isAdmin() { return admin; }
    @Override public String toString() { return id + " | " + name + " | " + email; }
}
