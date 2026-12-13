# LostLink - Campus Lost & Found (Java console app)

## Requirements
* JDK 17 or newer (JDK 21 recommended; developed and tested with JDK 21 rules, run on newer JDKs too)
* MySQL server (optional - the app works without it using its `lostlink-data.ser` file)
* MySQL Connector/J jar in `lib/` (only needed for MySQL)

## Compile and run
**Without MySQL:** `java` the app directly
```
mkdir -p out && javac -d out src/lostlink/*.java && java -cp out lostlink.LostLinkApp
```
**With MySQL (original scripts, unchanged):** `./run-unix.sh` (Linux/macOS) or `run-windows.bat` (Windows).
They compile with `lib/*` on the classpath and start with `-Dlostlink.jdbc=true`.

Get the driver with Maven (one time): `mvn dependency:copy-dependencies -DoutputDirectory=lib`
(or download `mysql-connector-j-8.4.0.jar` and put it in `lib/`).

MySQL settings (property `-D...` first, then environment variable, then default):

| Property | Environment variable | Default |
|---|---|---|
| lostlink.db.serverUrl | LOSTLINK_DB_SERVER_URL | jdbc:mysql://localhost:3306/ |
| lostlink.db.name | LOSTLINK_DB_NAME | lostlink_db |
| lostlink.db.user | LOSTLINK_DB_USER | root |
| lostlink.db.password | LOSTLINK_DB_PASSWORD | (empty) |

The database and tables are created automatically on first start.

## Run the automated tests (no MySQL needed)
`./run-tests.sh` or `run-tests.bat` - expects `PASSED: 267   FAILED: 0`.

## Default admin
`admin@lostlink.local` / `admin123` (if you already have a data file, your old admin password still works).

See `docs/CHANGES_AND_TESTS.md` for everything that changed, how each feature works and the test cases.
