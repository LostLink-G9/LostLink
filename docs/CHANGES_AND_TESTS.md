# LostLink - what changed, how it works, and how it was tested

Everything below was done **inside your existing project** (same package `lostlink`, same file names, same menus and
option numbers). Nothing was renamed or removed. MySQL is still the only database; the database name is still
`lostlink_db` and the existing `activity_history` table is untouched.

---------------------------------------------------------------------------------------------------------------

## 1. Honest status of MySQL testing (please read)

* This build environment has **no MySQL server** and could not download **Connector/J** (Maven Central is blocked
  there). So the MySQL code was **not run against a real MySQL server**.
* It *was* run against `test/lostlink/FakeMySql.java`: a test-only, in-memory stand-in for the MySQL driver/server that
  enforces primary keys, the UNIQUE e-mail, foreign keys, `ON DELETE CASCADE`, upsert, commit/rollback and MySQL error
  codes (1045, 1062, 1049, 1452, connection loss). It checks that every `?` parameter is bound to the right column, that
  transactions roll back, and that data round-trips. It **cannot** prove the SQL text is valid MySQL syntax.
* The SQL uses only standard MySQL 5.7/8 features (`CREATE TABLE IF NOT EXISTS`, `INSERT ... ON DUPLICATE KEY UPDATE`,
  `LIMIT`, `LIKE`, foreign keys), but **please do the 5-minute check in section 7 on your own machine**.
* The stand-in lives only in `test/` and is never compiled into or used by the app.

---------------------------------------------------------------------------------------------------------------

## 2. Problems found in the original project

| # | Problem | Where |
|---|---|---|
| 1 | If `lostlink-data.ser` could not be read, the app started empty and the **next save overwrote (destroyed) the file** | PersistenceManager |
| 2 | A crash while saving could leave a half-written data file | PersistenceManager |
| 3 | Passwords were stored as **plain text** | User |
| 4 | `reviewClaim` could throw `NullPointerException` (item missing) | LostLinkApp |
| 5 | If keyboard input ended (Ctrl+D / script end) the app crashed, and `readDate` could **loop forever** (`catch(Exception)`) | LostLinkApp |
| 6 | MySQL was only an activity log: no CRUD on real data, no tables for users/items/claims, nothing to restore from | JdbcHistoryManager |
| 7 | MySQL: no connect timeout, no retry, creating the database needed CREATE privilege even when it already existed, history read had no limit, errors shown as raw driver text | JdbcHistoryManager |
| 8 | CSV: duplicates found only by ID; no check for future/old dates, long text or bad IDs; quoted line breaks unsupported; cannot choose the file; claims could not be imported; imports were not reflected in MySQL or history; a failed export could destroy a good older file | CsvManager / LostLinkApp |
| 9 | Threads: matching thread **polled every 300 ms**, read the shared `users` map without a lock, item status was not `volatile`; menus iterated shared maps without the lock; the claim check-then-change was not one step; notification queue dropped messages at shutdown | MatchingService, DataStore, LostLinkApp, NotificationCenter |
| 10 | No input validation (blank names, future dates, very long text, weak e-mail pattern) | LostLinkApp |
| 11 | Match alerts only appeared on whoever's console was open; nothing was kept for the real owners | MatchingService |

---------------------------------------------------------------------------------------------------------------

## 3. Files

### Modified (existing)
| File | What changed |
|---|---|
| `src/lostlink/Item.java` | editable fields are `volatile`; new package-private `update(...)`. `matches()` rule **unchanged** |
| `src/lostlink/User.java` | passwords stored as salted PBKDF2 hashes; old plain-text accounts still log in and are upgraded automatically |
| `src/lostlink/Claim.java` | `volatile` status; extra constructor to restore a claim with its original time/status |
| `src/lostlink/DataStore.java` | synchronized methods, edit/remove with all indexes kept correct, personal inbox, snapshots, wait/notify work queue. Old `.ser` files still load |
| `src/lostlink/PersistenceManager.java` | atomic save (temp file + move), `.bak` backup, unreadable file is kept (renamed) not overwritten, `save` returns true/false, file name can be set with `-Dlostlink.data=` |
| `src/lostlink/NotificationCenter.java` | delivers queued messages before stopping; ignores `null` |
| `src/lostlink/MatchingService.java` | sleeps with `wait()`/`notify()` instead of polling; reads data under the lock; stores a personal notice for both owners; new `rankMatches(...)` |
| `src/lostlink/CsvManager.java` | rewritten internals, **same public methods** (`exportItems(store)`, `exportClaims(store)`, `importItems(store)`) plus new overloads and claims import |
| `src/lostlink/JdbcHistoryManager.java` | same class, same `initialize()`, `recordEvent(...)`, `showHistory()`; better connection management and errors; filtered history, purge, count |
| `src/lostlink/LostLinkApp.java` | all existing menu options kept with the same numbers; validation, thread-safety fixes, MySQL integration, new menus |
| `.gitignore` | ignores the new generated files |

### Created
| File | Purpose |
|---|---|
| `src/lostlink/JdbcRepository.java` | MySQL CRUD for users, items, claims (PreparedStatement, transactions, sync, restore, search, metadata) |
| `src/lostlink/Validator.java` | one place for input rules |
| `src/lostlink/Notice.java` | a personal inbox message |
| `src/lostlink/ReportService.java` | statistics (Streams + ExecutorService/Callable/Future) |
| `src/lostlink/AutoSaveService.java` | background auto-save (ScheduledExecutorService) + MySQL retry |
| `test/lostlink/LostLinkTests.java`, `test/lostlink/FakeMySql.java`, `test/com/mysql/cj/jdbc/Driver.java` | automated tests (267 checks) and the test-only MySQL stand-in |
| `run-tests.sh`, `run-tests.bat` | compile and run the tests |
| `pom.xml` | optional; lets Maven download `com.mysql:mysql-connector-j:8.4.0` into `lib/` |
| `lib/README.txt`, `README.md`, `docs/CHANGES_AND_TESTS.md` | documentation |

Not touched: `run-unix.sh`, `run-windows.bat` (they already compile with `lib/*` and enable MySQL), your `lostlink-data.ser`.
Left out of the new ZIP: the `hs_err_pid*.log` / `replay_pid*.log` JVM crash dumps (they were already in your `.gitignore`).
Those crashes say "insufficient memory for the Java Runtime" on your machine - they are not caused by LostLink code.

---------------------------------------------------------------------------------------------------------------

## 4. New and improved functionality (beginner-friendly)

### 4.1 MySQL (Connector/J) - `JdbcHistoryManager` + `JdbcRepository`
* **Think of it as a second copy.** The `.ser` file is still what the app reads from. Every change (register, report,
  claim, review, edit, delete, import) is also written to MySQL right after it is saved to the file. If MySQL is
  switched off, the app keeps working and remembers "MySQL is behind"; the background thread (every minute), the
  *Reconnect* option and the exit step then catch MySQL up.
* **Tables** (created automatically): `users`, `items`, `claims` (with primary keys, a unique e-mail, foreign keys and
  `ON DELETE CASCADE`) plus your existing `activity_history`.
* **CRUD:** *Create/Update* = `INSERT ... ON DUPLICATE KEY UPDATE` (saving twice never makes duplicates);
  *Read* = find one item, search, counts with `GROUP BY`; *Update* = `UPDATE items SET status = ?` (prints the number of
  rows changed); *Delete* = `DELETE FROM items WHERE item_id = ?` (claims go with it).
* **PreparedStatement everywhere a value is used**, so text like `x'); DROP TABLE items; --` is only ever data. Search
  text is escaped so `%` and `_` are matched literally.
* **Transactions:** approving a claim changes up to 3 rows (claim + found item + lost item). They are saved in one
  transaction: either all are stored or `rollback()` undoes everything. The full sync is also one transaction.
* **Connection management:** one central `openConnection()`, 5-second login timeout, 5-second connect timeout, one retry
  on a short network problem, connections always closed with try-with-resources. On first start the database is created
  only if it does not exist (so a user without CREATE privilege still works when the database is already there).
* **Friendly errors:** `JdbcHistoryManager.describe(SQLException)` turns codes like 1045/1049/1062/1452 and `08xxx`
  into a readable sentence and adds `[SQLState, code]`.
* **Safe by design:** syncing **never deletes** from MySQL, so an empty/lost local file can never wipe the database.
* **Restore:** *Restore missing records from MySQL* copies records that are in MySQL but not in the app (e.g. after losing
  the `.ser` file). It never overwrites local records; users keep their passwords (hashes are stored).
* **Admin > 9. MySQL database tools:** 1 database info (`DatabaseMetaData` + `ResultSetMetaData`), 2 sync all, 3 restore
  missing, 4 search items in MySQL, 5 compare local vs MySQL counts, 6 filtered history, 7 delete old history,
  8 reconnect, 9 delete an item record from MySQL only. *Admin > 6* (activity history) still works and now shows the
  latest 200 rows.

### 4.2 CSV - `CsvManager` (Admin > 7)
* Export items / claims; choose the file name (Enter = the old default `lostlink-items.csv` / `lostlink-claims.csv`).
  Export writes a temp file first, so a failure never destroys an older good file.
* Import items (option 3, as before) and **import claims (new option 4)**.
* **Duplicates** are detected by ID *and* by content (same owner, type, name, category, place and date), also inside
  the same file. Duplicates are counted separately from invalid rows.
* **Invalid data** is checked per row: wrong column count, bad/future/too-old date, unknown owner, unknown type/status,
  blank or over-long text, bad ID characters, unclosed quotes. One bad row never stops the import.
* A summary is printed and skipped rows are saved with the reason to `<file>.rejected.csv`.
* Works with Excel files (BOM, `\r\n`), quoted commas/quotes/line breaks, blank lines, any header letter-case. A blank
  `id` column gets a new ID. Text starting with `= + - @` is exported with a leading `'` (so a spreadsheet cannot run it as
  a formula) and the `'` is removed again on import - the round trip is exact.
* Claims rules: item must exist and be a FOUND report; claimant must exist and not be the finder; one active claim per item.
  `PENDING` marks the item CLAIMED; `APPROVED` marks it RETURNED.
* After an import the app keeps ID counters unique, saves, syncs MySQL and writes a history event.

### 4.3 Multithreading / synchronization
* Every `DataStore` change is `synchronized` on the store (same lock used by save, matching and auto-save), so saving
  while other threads work can no longer fail or save half-done data. Menus now work on snapshots.
* **Matching thread** sleeps in `wait()` and is woken by `notifyAll()` when a report is added (was: polling every 300 ms).
* Two students can no longer win the same item (the "is it still OPEN?" check and the change are one step).
* **AutoSaveService** (`ScheduledExecutorService`), **ReportService** (`ExecutorService` + `Callable` + `Future`).
* Shutdown stops the auto-save, matching and notification threads, waits for them, then saves.
* Lock rule used in the code: *MySQL write lock -> store lock*, and JDBC is never called while holding the store lock
  (this prevents deadlocks).

### 4.4 Other new features and fixes
* **Notifications inbox** (Student 7 / Admin 11): personal messages for matches, new claims, approved/rejected claims.
  Unread count is shown at login and in the menu. Stored in the data file.
* **Find possible matches** (Student 9): ranks open reports of the opposite type with a score.
* **Edit / delete my report** (Student 8): only OPEN reports; deletion is blocked if the report has claim history.
* **Change password** (Student 10).
* **Statistics** (Admin 8): totals, by type/status, recovery rate, reports open 30+ days, claims, top categories and places.
* **Manage** (Admin 10): list users, view all claims, change an item's status, delete a report (with all its claims).
* **Login protection:** 3 wrong passwords lock that e-mail for 30 seconds. Old plain-text passwords are upgraded to hashes
  at the next successful login.
* **Validation:** names 2-100, category 2-50, place 2-100, description <= 500, date not in the future, better e-mail check.
* **Data safety:** atomic save, `.bak` copy, unreadable data file is kept (renamed `.corrupt-<time>`) instead of overwritten.
* **Robust input:** closing the input ends the app cleanly (data saved); `readDate` no longer loops forever.

---------------------------------------------------------------------------------------------------------------

## 5. Compile and run

```
# Linux / macOS                      # Windows
./run-unix.sh                        run-windows.bat           (with MySQL; needs the jar in lib/)

# without MySQL, any OS
mkdir -p out && javac -d out src/lostlink/*.java && java -cp out lostlink.LostLinkApp

# automated tests
./run-tests.sh                       run-tests.bat
```
Get Connector/J: `mvn dependency:copy-dependencies -DoutputDirectory=lib`  (or put `mysql-connector-j-8.4.0.jar` in `lib/`).
Java 17+ is required (the project already used `instanceof` patterns and switch arrows); tested with JDK 21 rules.

---------------------------------------------------------------------------------------------------------------

## 6. Test cases and expected results

### 6.1 Automated: `./run-tests.sh`  ->  `PASSED: 267   FAILED: 0`
| Group | What is checked (examples) |
|---|---|
| 1 Users | hash not plain text; right/wrong/null password; two hashes differ; hashed value reused when restoring |
| 2 Old file | **your real `lostlink-data.ser`** loads (4 users, 3 items, 1 claim); old admin password works; upgrade works; no NullPointerException for the new inbox; re-save and re-load |
| 3 Validation | trimming, length limits, e-mail, password, future date, ID characters |
| 4 DataStore | edit keeps date index/sorted set right; delete removes item + claims everywhere; inbox; wait/notify wakes within ms; timeout; interrupt |
| 5 Persistence | round trip; `.bak`; no temp files; corrupt file renamed, not overwritten |
| 6 CSV items | exact round trip (commas, quotes, `= + -` text); re-import = all duplicates; 9 invalid kinds + 2 duplicate kinds + BOM/CRLF/blank id/quoted line break in one file; wrong header, empty/missing/binary file, unclosed quote; rejected file |
| 7 CSV claims | rules above, item status effects, round trip |
| 8 Matching | original `matches()` rule unchanged; ranking; background thread creates notices for both owners and a console notification; stops on shutdown |
| 9 Threads | 8 writer threads + saver + reader at once: nothing lost, no exception; 16 threads claim one item -> exactly 1 wins |
| 10 Report | recovery rate, stale items, counts, executor-built report text |
| 11-14 MySQL (simulated) | disabled / wrong password / server down / invalid DB name / first-run database creation / retry; CRUD with exact column binding; injection text stays data; clipping; rollback leaves old values; later automatic repair; MySQL down mid-run does not crash; 450-row batch sync; sync never deletes; restore; damaged row skipped; LIKE escaping; GROUP BY; history filter/purge/clipping; metadata output |

### 6.2 Manual (console) test cases - actually executed with the real `LostLinkApp`
| # | Steps | Expected output |
|---|---|---|
| M1 | Login `admin@lostlink.local` / `admin123` using the **old** data file | `Welcome, Campus Admin!` |
| M2 | Login with a wrong password | `Invalid email or password.` |
| M3 | Wrong password 3 times | `Too many failed attempts. Login for this email is locked for 30 seconds.`; trying again: `... Try again in 30 seconds.` |
| M4 | Register with password `ab` | `Password must contain at least 4 characters.` |
| M5 | Register Asha, then Ravi | `Registration successful. Your user ID is U004.` / `U005.` |
| M6 | Report a LOST item with date `2031-01-01` | `The date cannot be in the future.` then asks again; with `2025-03-01`: `Report submitted. Item ID: I0100` |
| M7 | Student 9 (find matches) for I0100 after Ravi reported "Umbrella blue" | `score 7 \| I0101 \| FOUND \| Umbrella blue ...` |
| M8 | Asha claims I0101; admin approves | `Claim submitted with ID C0002...`; `Claim review completed.`; Asha's inbox: `Your claim C0002 for item I0101 was APPROVED...` |
| M9 | Admin 8 (statistics) | Overview, Claims, Top categories, Top locations sections |
| M10 | A found "wallet" report while a LOST "Black Wallet" (same category) exists | `[BACKGROUND NOTIFICATION] Possible match: wallet (I0100) may match Black Wallet (I0099)...` and an inbox notice |
| M11 | Admin 7 > 1, 2, 3, 4 with default names | `Items exported successfully: lostlink-items.csv (3 rows)`; re-import: `Imported: 0 / Duplicates skipped: 3 / Invalid rows skipped: 0` and a `.rejected.csv` file |
| M12 | Admin 9 > 5 (compare) | `users 4 4 OK`, `items 3 3 OK`, `claims 1 1 OK` |
| M13 | Close the input in the middle of a prompt | `Input closed. Saving and exiting.` / `Thank you for using LostLink.` |
| M14 | Edit a report and enter a bad date | `Use the format YYYY-MM-DD.` then asks again |

(M10-M12 ran with the simulated MySQL; M1-M9, M13 ran without MySQL.)

---------------------------------------------------------------------------------------------------------------

## 7. Five-minute check with your real MySQL (recommended)

1. Start MySQL; put the Connector/J jar in `lib/` (or run the Maven command above).
2. `./run-unix.sh` (or `run-windows.bat`). Expected first lines:
   `MySQL connected. Activity history is enabled (database: lostlink_db).` and
   `MySQL synchronised: N users, N items, N claims.`
3. In MySQL: `USE lostlink_db; SHOW TABLES;` -> `activity_history, claims, items, users`.
   `SELECT * FROM items;` shows your items.
4. Log in as admin -> 9 -> 1 (Database information) and 9 -> 5 (Compare) -> all rows `OK`.
5. If something fails, the message ends with `[SQLState=..., code=...]` - send me that line.
   Common fixes: wrong user/password -> set `LOSTLINK_DB_USER` / `LOSTLINK_DB_PASSWORD`;
   for MySQL 8 users with `caching_sha2_password` over a non-SSL connection you may need
   `?allowPublicKeyRetrieval=true` added in `JdbcHistoryManager.URL_OPTIONS`.

## 8. Known limits
* Items/claims deleted while MySQL was offline stay in MySQL until you use *Delete an item record from MySQL only*
  (by design, so a sync can never wipe the database).
* Passwords are typed in plain on the console (a Java `Scanner` cannot hide input in an IDE).
* Notices are kept per user in the data file, not in MySQL.
