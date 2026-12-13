package lostlink;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Automated tests for LostLink (plain Java, no extra libraries). Run with run-tests.sh / run-tests.bat.
 * The MySQL tests use FakeMySql, an in-memory stand-in for the MySQL server (see its header for its limits).
 */
public final class LostLinkTests {
    static int passed, failed;
    static final List<String> failures = new ArrayList<>();
    static Path tmp;

    public static void main(String[] args) throws Exception {
        tmp = Files.createTempDirectory("lostlink-tests");
        String legacy = args.length > 0 ? args[0] : "lostlink-data.ser";
        System.setProperty("lostlink.legacyData", legacy);
        run("1. Users and passwords", LostLinkTests::testUsers);
        run("2. Old save file still loads", LostLinkTests::testLegacyFile);
        run("3. Input validation", LostLinkTests::testValidator);
        run("4. DataStore (indexes, delete, inbox, wait/notify)", LostLinkTests::testDataStore);
        run("5. File persistence (atomic save, backup, corrupt file)", LostLinkTests::testPersistence);
        run("6. CSV export / import", LostLinkTests::testCsvItems);
        run("7. CSV claims import", LostLinkTests::testCsvClaims);
        run("8. Matching rules and background matching thread", LostLinkTests::testMatching);
        run("9. Multithreading and synchronization", LostLinkTests::testConcurrency);
        run("10. Statistics report (streams + executor)", LostLinkTests::testReport);
        run("11. MySQL: connection management", LostLinkTests::testJdbcConnection);
        run("12. MySQL: CRUD with PreparedStatement", LostLinkTests::testJdbcCrud);
        run("13. MySQL: transactions and failures", LostLinkTests::testJdbcTransactions);
        run("14. MySQL: sync, restore, search, history, metadata", LostLinkTests::testJdbcIntegration);
        System.out.println("\n==============================================");
        System.out.println("PASSED: " + passed + "   FAILED: " + failed);
        failures.forEach(f -> System.out.println("  FAILED -> " + f));
        System.out.println("==============================================");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ tiny test framework
    interface Body { void run() throws Exception; }
    static void run(String title, Body body) {
        System.out.println("\n### " + title);
        try { body.run(); }
        catch (Throwable t) {
            failed++; failures.add(title + " crashed: " + t);
            System.out.println("  [FAIL] test crashed: " + t);
            t.printStackTrace(System.out);
        }
    }
    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; failures.add(name); System.out.println("  [FAIL] " + name); }
    }
    static void eq(String name, Object expected, Object actual) {
        boolean ok = Objects.equals(expected, actual);
        check(ok ? name : name + "  (expected <" + expected + "> but was <" + actual + ">)", ok);
    }
    static String capture(Body body) throws Exception {
        PrintStream old = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try { body.run(); } finally { System.setOut(old); }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ helpers
    static final LocalDate TODAY = LocalDate.now();
    static DataStore newStore() {
        DataStore s = new DataStore();
        s.addUser(new User("ADMIN", "Campus Admin", "admin@lostlink.local", "admin123", true));
        s.addUser(new User("U001", "Asha", "asha@example.com", "pass1234", false));
        s.addUser(new User("U002", "Ravi", "ravi@example.com", "pass5678", false));
        return s;
    }
    static Item item(String id, String owner, String name, String category, String desc, String loc, LocalDate date, Item.Type type) {
        return new Item(id, owner, name, category, desc, loc, date, type);
    }
    static Path write(String fileName, String content) throws Exception {
        Path p = tmp.resolve(fileName);
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }
    static void useDataFile(String name) { System.setProperty("lostlink.data", tmp.resolve(name).toString()); }

    // ================================================================== 1
    static void testUsers() {
        User u = new User("U9", "Test", "t@example.com", "secret1", false);
        check("password is stored as a PBKDF2 hash, not plain text", u.getPassword().startsWith(User.HASH_PREFIX) && !u.getPassword().contains("secret1"));
        check("correct password is accepted", u.checkPassword("secret1"));
        check("wrong password is rejected", !u.checkPassword("secret2"));
        check("null password is rejected", !u.checkPassword(null));
        User v = new User("U8", "Test2", "t2@example.com", "secret1", false);
        check("same password gives a different hash (random salt)", !u.getPassword().equals(v.getPassword()));
        User copy = new User("U7", "Copy", "c@example.com", u.getPassword(), false);
        check("an already hashed value is kept as it is (used when restoring from MySQL)", copy.getPassword().equals(u.getPassword()) && copy.checkPassword("secret1"));
        u.setPassword("newpass");
        check("setPassword changes the password", u.checkPassword("newpass") && !u.checkPassword("secret1"));
    }

    // ================================================================== 2
    static void testLegacyFile() throws Exception {
        Path source = Paths.get(System.getProperty("lostlink.legacyData"));
        if (!Files.exists(source)) { check("legacy data file present (skipped: " + source + " not found)", true); return; }
        Path copy = tmp.resolve("legacy-copy.ser");
        Files.copy(source, copy, StandardCopyOption.REPLACE_EXISTING);   // never touch the original file
        System.setProperty("lostlink.data", copy.toString());
        DataStore ds = PersistenceManager.load();
        check("old lostlink-data.ser loads without being moved aside", Files.exists(copy));
        User admin = ds.users().get("ADMIN");
        check("old admin account is found", admin != null);
        check("old plain-text password is detected as legacy", admin != null && admin.usesLegacyPassword());
        check("old plain-text password still works for login", admin != null && admin.checkPassword("admin123"));
        check("wrong password is still rejected for old account", admin != null && !admin.checkPassword("nope"));
        admin.setPassword("admin123");
        check("password upgrade to hash keeps the same password working", !admin.usesLegacyPassword() && admin.checkPassword("admin123"));
        check("notices list exists after loading an old file (no NullPointerException)", ds.noticesFor("ADMIN").isEmpty());
        ds.addNotice("ADMIN", "hello");
        eq("a notice can be added to an old store", 1, ds.unreadCount("ADMIN"));
        check("old store can be saved again", PersistenceManager.save(ds));
        DataStore again = PersistenceManager.load();
        eq("old data survives save and load (items)", ds.items().size(), again.items().size());
        eq("old data survives save and load (claims)", ds.claims().size(), again.claims().size());
        System.out.println("  (legacy file contains " + ds.users().size() + " users, " + ds.items().size() + " items, " + ds.claims().size() + " claims)");
    }

    // ================================================================== 3
    static void testValidator() {
        eq("text trims and collapses spaces", "a b c", Validator.text("F", "  a   b\tc \n", 1, 10));
        eq("line breaks become spaces", "line1 line2", Validator.text("F", "line1\nline2", 1, 20));
        expectError("too short text is rejected", () -> Validator.text("Name", "a", 2, 5));
        expectError("too long text is rejected", () -> Validator.text("Name", "abcdefg", 2, 5));
        expectError("blank required text is rejected", () -> Validator.text("Name", "   ", 1, 5));
        eq("optional text may be empty", "", Validator.text("Description", "", 0, 5));
        eq("email is lower-cased", "a.b@x.com", Validator.email(" A.B@X.com "));
        expectError("email without domain dot is rejected", () -> Validator.email("a@b"));
        expectError("email with spaces is rejected", () -> Validator.email("a b@c.com"));
        expectError("email without @ is rejected", () -> Validator.email("abc.com"));
        eq("admin email is valid", "admin@lostlink.local", Validator.email("admin@lostlink.local"));
        expectError("password shorter than 4 is rejected", () -> Validator.password("abc"));
        expectError("password that looks like a stored hash is rejected", () -> Validator.password("pbkdf2$1$2$3"));
        eq("good password accepted", "abcd", Validator.password("abcd"));
        expectError("future date is rejected", () -> Validator.reportDate(TODAY.plusDays(1)));
        expectError("year 1999 is rejected", () -> Validator.reportDate(LocalDate.of(1999, 12, 31)));
        eq("today is accepted", TODAY, Validator.reportDate(TODAY));
        eq("record id is upper-cased", "I0001", Validator.recordId("id", " i0001 "));
        expectError("record id with bad characters is rejected", () -> Validator.recordId("id", "I 1!"));
    }
    static void expectError(String name, Runnable r) {
        try { r.run(); check(name + " (no error thrown)", false); }
        catch (IllegalArgumentException e) { check(name + " -> \"" + e.getMessage() + "\"", true); }
    }

    // ================================================================== 4
    static void testDataStore() throws Exception {
        DataStore s = newStore();
        Item a = item("I0001", "U001", "Wallet", "Accessories", "", "Library", TODAY.minusDays(5), Item.Type.LOST);
        Item b = item("I0002", "U002", "Keys", "Keys", "", "Canteen", TODAY.minusDays(3), Item.Type.FOUND);
        Item c = item("I0003", "U001", "Phone", "Electronics", "", "Lab", TODAY.minusDays(1), Item.Type.LOST);
        s.addItem(a); s.addItem(b); s.addItem(c);
        eq("itemsOn finds the item for its date", List.of(a), s.itemsOn(a.getDate()));
        eq("newest item is first in the sorted set", "I0003", s.sortedItems().first().getId());
        LocalDate newDate = TODAY.minusDays(10);
        check("updateItem succeeds", s.updateItem(a, "Black wallet", "Accessories", "leather", "Library desk", newDate));
        eq("update changes the name", "Black wallet", a.getName());
        eq("old date no longer lists the item", 0, s.itemsOn(TODAY.minusDays(5)).size());
        eq("new date lists the item", 1, s.itemsOn(newDate).size());
        eq("oldest item is now last in the sorted set", "I0001", s.sortedItems().last().getId());
        eq("sorted set still has 3 items after edit", 3, s.sortedItems().size());

        Claim claim = new Claim("C0001", "I0002", "U001", "proof");
        s.addClaim(claim);
        check("removeItem works", s.removeItem("I0002"));
        check("item is gone", s.items().get("I0002") == null);
        check("its claims are gone", s.claims().isEmpty());
        check("it is gone from the history list, sorted set, date index and queue",
                s.itemHistory().stream().noneMatch(i -> i.getId().equals("I0002")) && s.sortedItems().size() == 2
                        && s.itemsOn(b.getDate()).isEmpty() && !s.pendingTaskIds().contains("I0002"));
        check("removing an unknown item returns false", !s.removeItem("NOPE"));

        s.addNotice("U001", "m1"); s.addNotice("U001", "m2"); s.addNotice("U002", "other"); s.addNotice("GHOST", "x");
        eq("unread count per user", 2, s.unreadCount("U001"));
        eq("notice for an unknown user is ignored", 0, s.noticesFor("GHOST").size());
        s.markAllRead("U001");
        eq("mark all read", 0, s.unreadCount("U001"));
        eq("other users are not affected", 1, s.unreadCount("U002"));

        s.rememberSearch("a"); s.rememberSearch("b"); s.rememberSearch("a");
        eq("repeated search moves to the newest position", new ArrayList<>(List.of("b", "a")), new ArrayList<>(s.recentSearches()));
        for (int i = 0; i < 15; i++) s.rememberSearch("q" + i);
        eq("only the 10 newest searches are kept", 10, s.recentSearches().size());

        // wait/notify: the consumer must wake up as soon as an item is queued, not after a polling delay
        DataStore w = newStore();
        w.pendingTaskIds().clear();
        long start = System.nanoTime();
        Thread producer = new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            w.addItem(item("I0100", "U001", "Bag", "Bags", "", "Gate", TODAY, Item.Type.LOST));
        });
        producer.start();
        String got = w.takePendingTask(5000);
        long ms = (System.nanoTime() - start) / 1_000_000;
        eq("takePendingTask returns the queued item", "I0100", got);
        check("consumer was woken by notify (took " + ms + " ms, < 1500 ms)", ms < 1500);
        long t0 = System.nanoTime();
        eq("takePendingTask times out with null when nothing arrives", null, w.takePendingTask(200));
        check("timeout was respected", (System.nanoTime() - t0) / 1_000_000 >= 150);
        Thread waiter = new Thread(() -> { try { w.takePendingTask(60_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
        waiter.start(); Thread.sleep(100); waiter.interrupt(); waiter.join(2000);
        check("a waiting consumer can be interrupted for shutdown", !waiter.isAlive());
    }

    // ================================================================== 5
    static void testPersistence() throws Exception {
        useDataFile("p1.ser");
        DataStore s = newStore();
        s.addItem(item("I0001", "U001", "Wallet", "Accessories", "", "Library", TODAY, Item.Type.LOST));
        s.addNotice("U001", "hi");
        check("save returns true", PersistenceManager.save(s));
        DataStore loaded = PersistenceManager.load();
        eq("items survive save/load", 1, loaded.items().size());
        eq("users survive save/load", 3, loaded.users().size());
        eq("notices survive save/load", 1, loaded.unreadCount("U001"));
        check("password hash survives save/load", loaded.users().get("U001").checkPassword("pass1234"));
        check("no .bak after the first save", !Files.exists(tmp.resolve("p1.ser.bak")));
        s.addItem(item("I0002", "U002", "Keys", "Keys", "", "Gate", TODAY, Item.Type.FOUND));
        PersistenceManager.save(s);
        check(".bak (previous version) exists after the second save", Files.exists(tmp.resolve("p1.ser.bak")));
        try (var stream = Files.list(tmp)) {
            check("no temporary files are left behind", stream.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
        Files.writeString(tmp.resolve("p1.ser"), "this is not a valid data file");
        String output = capture(() -> {
            DataStore fresh = PersistenceManager.load();
            eq("a corrupt file gives an empty store", 0, fresh.items().size());
        });
        check("the user is told about the problem", output.contains("Could not load saved data"));
        try (var stream = Files.list(tmp)) {
            check("the corrupt file was kept (renamed), not overwritten",
                    stream.anyMatch(p -> p.getFileName().toString().startsWith("p1.ser.corrupt-")));
        }
        check("original name is free again", !Files.exists(tmp.resolve("p1.ser")));
    }

    // ================================================================== 6
    static final String H = "id,ownerId,name,category,description,location,date,type,status\n";
    static void testCsvItems() throws Exception {
        DataStore src = newStore();
        src.addItem(item("I0001", "U001", "Black wallet, leather", "Accessories", "has \"initials\" AB", "Library", TODAY.minusDays(2), Item.Type.LOST));
        Item returned = item("I0002", "U002", "Keys", "Keys", "three keys", "Canteen", TODAY.minusDays(1), Item.Type.FOUND);
        returned.setStatus(Item.Status.RETURNED);
        src.addItem(returned);
        src.addItem(item("I0003", "U001", "=SUM(1+1)", "Misc", "'=quoted", "-Lab", TODAY, Item.Type.FOUND));
        Path file = tmp.resolve("export.csv");
        eq("export returns number of rows", 3, CsvManager.exportItems(src, file));
        String text = Files.readString(file);
        check("export starts with the header", text.startsWith("id,ownerId,name,category,description,location,date,type,status"));
        check("formula-like text is neutralised in the file", text.contains("\"'=SUM(1+1)\"") && text.contains("\"'-Lab\""));
        check("no temporary files left by export", !Files.exists(tmp.resolve("export.csv.tmp")));

        DataStore dst = newStore();
        String out = capture(() -> {
            CsvManager.ImportResult r = CsvManager.importItems(dst, file, null);
            eq("round trip imports all rows", 3, r.imported);
            eq("round trip has no duplicates", 0, r.duplicates);
            eq("round trip has no invalid rows", 0, r.invalid);
        });
        check("summary is printed", out.contains("--- IMPORT SUMMARY (items) ---") && out.contains("Imported: 3"));
        boolean same = true;
        for (Item o : src.snapshotItems()) {
            Item n = dst.items().get(o.getId());
            same &= n != null && n.getName().equals(o.getName()) && n.getDescription().equals(o.getDescription())
                    && n.getLocation().equals(o.getLocation()) && n.getCategory().equals(o.getCategory())
                    && n.getDate().equals(o.getDate()) && n.getType() == o.getType() && n.getStatus() == o.getStatus();
        }
        check("every field survives export -> import exactly (commas, quotes, = + - text, statuses)", same);

        // importing the same file again: everything is a duplicate
        capture(() -> {
            CsvManager.ImportResult r = CsvManager.importItems(dst, file, null);
            eq("re-import: nothing imported", 0, r.imported);
            eq("re-import: all 3 rows are duplicates", 3, r.duplicates);
            check("re-import: no invalid rows", r.invalid == 0);
        });
        eq("store unchanged after duplicate import", 3, dst.items().size());

        // invalid rows, duplicates by content, blank id
        String bad = H
                + "I0010,U001,Umbrella,Misc,blue,Gate,2025-01-05,LOST,OPEN\n"                    // valid
                + "I0011,U001,Bottle,Misc,steel,Gate,2025-13-40,LOST,OPEN\n"                     // bad date
                + "I0012,U001,Bottle,Misc,steel,Gate," + TODAY.plusDays(3) + ",LOST,OPEN\n"      // future date
                + "I0013,U999,Bottle,Misc,steel,Gate,2025-01-05,LOST,OPEN\n"                     // unknown owner
                + "I0014,U001,Bottle,Misc,steel,Gate,2025-01-05,MISSING,OPEN\n"                  // bad type
                + "I0015,U001,Bottle,Misc,steel,Gate,2025-01-05,LOST,DONE\n"                     // bad status
                + "I0016,U001,Bottle,Misc,steel,Gate,2025-01-05\n"                               // too few columns
                + "I0017,U001,   ,Misc,steel,Gate,2025-01-05,LOST,OPEN\n"                        // blank name
                + "I0018,U001," + "x".repeat(101) + ",Misc,steel,Gate,2025-01-05,LOST,OPEN\n"    // name too long
                + "I 19!,U001,Bottle,Misc,steel,Gate,2025-01-05,LOST,OPEN\n"                     // bad id
                + "I0010,U002,Other,Misc,x,Gate,2025-01-05,LOST,OPEN\n"                          // duplicate id
                + "I0021,U001,umbrella,misc,blue,gate,2025-01-05,lost,open\n"                    // same content as I0010 (case-insensitive)
                + ",U002,Scarf,Clothes,red,Hall,2025-02-01,FOUND,\n"                              // blank id + blank status -> generated, OPEN
                + "\n"                                                                           // blank line is ignored
                + "I0022,u002,Charger,Electronics,\"multi\nline\",Hall,2025-02-02,FOUND,OPEN\n"  // quoted line break, lower-case owner
                + "I0023,U001,Cap,Clothes,x,Hall,2025-02-03,LOST,OPEN\n";                        // valid
        Path badFile = write("bad.csv", "﻿" + bad.replace("\n", "\r\n"));   // Excel style: BOM + CRLF
        DataStore d2 = newStore();
        AtomicInteger seq = new AtomicInteger(500);
        final CsvManager.ImportResult[] holder = new CsvManager.ImportResult[1];
        String out2 = capture(() -> holder[0] = CsvManager.importItems(d2, badFile, () -> "I" + seq.getAndIncrement()));
        CsvManager.ImportResult r = holder[0];
        eq("valid rows imported (Umbrella, Scarf, Charger, Cap)", 4, r.imported);
        eq("duplicates found (same id, same content)", 2, r.duplicates);
        eq("invalid rows found", 9, r.invalid);
        check("good rows before AND after bad rows were imported", d2.items().containsKey("I0010") && d2.items().containsKey("I0023"));
        check("blank id got a generated id", d2.items().containsKey("I500") && d2.items().get("I500").getName().equals("Scarf")
                && d2.items().get("I500").getStatus() == Item.Status.OPEN);
        Item charger = d2.items().get("I0022");
        check("quoted line break was handled and owner id matched case-insensitively",
                charger != null && charger.getDescription().equals("multi line") && charger.getOwnerId().equals("U002"));
        check("messages mention the reason", out2.contains("Line 3 skipped: Date '2025-13-40'") && out2.contains("does not exist"));
        check("line numbers refer to the real file line", r.messages.stream().anyMatch(m -> m.startsWith("Line 3 ")) && r.messages.stream().anyMatch(m -> m.startsWith("Line 12 ")));
        check("rejected rows were saved to a file", r.rejectedFile != null && Files.exists(r.rejectedFile));
        long rejectedLines = Files.readAllLines(r.rejectedFile).size() - 1;
        eq("rejected file lists every skipped row", 11L, rejectedLines);
        check("bad data never entered the store", d2.items().size() == 4 && d2.items().values().stream().noneMatch(i -> i.getName().equals("Bottle")));

        // whole-file problems
        capture(() -> {
            CsvManager.ImportResult missing = CsvManager.importItems(newStore(), tmp.resolve("nothing.csv"), null);
            check("missing file is reported, not thrown", missing.fileProblem && missing.imported == 0);
            CsvManager.ImportResult empty = CsvManager.importItems(newStore(), write("empty.csv", ""), null);
            check("empty file is reported", empty.fileProblem);
            CsvManager.ImportResult header = CsvManager.importItems(newStore(), write("hdr.csv", "a,b,c\n1,2,3\n"), null);
            check("wrong header is reported", header.fileProblem && header.imported == 0);
            CsvManager.ImportResult headerOnly = CsvManager.importItems(newStore(), write("onlyhdr.csv", H), null);
            check("header-only file imports nothing without error", !headerOnly.fileProblem && headerOnly.imported == 0);
            CsvManager.ImportResult caseHdr = CsvManager.importItems(newStore(), write("case.csv", "ID, OwnerId ,NAME,Category,Description,Location,Date,Type,Status\nI0001,U001,Pen,Misc,,Hall,2025-01-01,LOST,OPEN\n"), null);
            check("header is matched ignoring case and spaces", caseHdr.imported == 1);
            CsvManager.ImportResult unclosed = CsvManager.importItems(newStore(), write("unclosed.csv", H + "I0001,U001,\"Pen,Misc,,Hall,2025-01-01,LOST,OPEN\nI0002,U001,Cap,Misc,,Hall,2025-01-01,LOST,OPEN\n"), null);
            check("unclosed quote is reported as an invalid row (no crash)", unclosed.invalid == 1 && unclosed.imported == 0);
            CsvManager.ImportResult afterQuote = CsvManager.importItems(newStore(), write("afterq.csv", H + "I0001,U001,\"Pen\"x,Misc,,Hall,2025-01-01,LOST,OPEN\n"), null);
            check("text after a closing quote is rejected", afterQuote.invalid == 1);
            Files.write(tmp.resolve("binary.csv"), new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0xC3, (byte) 0x28, 10, 11});
            CsvManager.ImportResult binary = CsvManager.importItems(newStore(), tmp.resolve("binary.csv"), null);
            check("a non-UTF-8 file is reported, not thrown", binary.fileProblem);
            CsvManager.ImportResult dir = CsvManager.importItems(newStore(), tmp, null);
            check("a folder instead of a file is reported", dir.fileProblem);
        });
        // original single-argument API still works (reads lostlink-items.csv from the working directory)
        Path cwdFile = Paths.get(CsvManager.ITEMS_FILE);
        boolean existed = Files.exists(cwdFile);
        if (!existed) {
            capture(() -> eq("legacy importItems(store) with no file returns 0", 0, CsvManager.importItems(newStore())));
        }
        // parser details
        List<CsvManager.Record> recs = CsvManager.parse("a,\"b,\"\"c\"\"\",d\r\n\r\n\"x\ny\",,z");
        eq("parser: 2 records (the fully blank line is skipped)", 2, recs.size());
        eq("parser: quotes and commas", List.of("a", "b,\"c\"", "d"), recs.get(0).fields);
        eq("parser: record with line break inside quotes starts on line 3", 3, recs.get(1).line);
        eq("parser: line break kept inside the quoted value", "x\ny", recs.get(1).fields.get(0));
        eq("protect/unprotect are exact inverses", true,
                List.of("=1", "+1", "-1", "@a", "'=a", "''-b", "plain", "'plain", "", "\t x").stream()
                        .allMatch(v -> CsvManager.unprotect(CsvManager.protect(v)).equals(v)));
    }

    // ================================================================== 7
    static void testCsvClaims() throws Exception {
        DataStore s = newStore();
        s.addUser(new User("U003", "Mia", "mia@example.com", "pass0000", false));
        Item found = item("I0001", "U002", "Keys", "Keys", "", "Gate", TODAY.minusDays(3), Item.Type.FOUND);
        Item found2 = item("I0002", "U002", "Bag", "Bags", "", "Gate", TODAY.minusDays(3), Item.Type.FOUND);
        Item found3 = item("I0003", "U002", "Pen", "Misc", "", "Gate", TODAY.minusDays(3), Item.Type.FOUND);
        Item lost = item("I0004", "U001", "Cap", "Clothes", "", "Gate", TODAY.minusDays(3), Item.Type.LOST);
        s.addItem(found); s.addItem(found2); s.addItem(found3); s.addItem(lost);
        String hdr = "id,itemId,claimantId,proof,status,submittedAt\n";
        String csv = hdr
                + "C0001,I0001,U001,\"has a red tag\",PENDING,2025-03-01T10:15:30\n"             // valid -> item CLAIMED
                + "C0002,I0001,U003,other proof,PENDING,2025-03-02T10:00:00\n"                    // second active claim on the same item
                + "C0001,I0002,U001,dup id,PENDING,2025-03-02T10:00:00\n"                         // duplicate id
                + "C0003,I0002,U002,own item,PENDING,2025-03-02T10:00:00\n"                       // finder claims own item
                + "C0004,I0004,U002,lost item,PENDING,2025-03-02T10:00:00\n"                      // not a FOUND report
                + "C0005,I0999,U001,missing item,PENDING,2025-03-02T10:00:00\n"                   // unknown item
                + "C0006,I0002,U099,missing user,PENDING,2025-03-02T10:00:00\n"                   // unknown claimant
                + "C0007,I0002,U001,,PENDING,2025-03-02T10:00:00\n"                               // empty proof
                + "C0008,I0002,U001,bad time,PENDING,yesterday\n"                                 // bad time
                + "C0009,I0002,U001,bad status,WAITING,2025-03-02T10:00:00\n"                     // bad status
                + "C0010,I0002,U001,approved one,APPROVED,2025-03-03T09:00:00\n"                  // valid -> item RETURNED
                + "C0011,I0003,U001,rejected one,REJECTED,2025-03-04T09:00:00\n"                  // valid, item stays OPEN
                + "C0012,I0003,U003,after a rejection,PENDING,2025-03-05T09:00:00\n";             // valid: only a REJECTED claim existed
        Path file = write("claims.csv", csv);
        final CsvManager.ImportResult[] h = new CsvManager.ImportResult[1];
        capture(() -> h[0] = CsvManager.importClaims(s, file));
        CsvManager.ImportResult r = h[0];
        eq("valid claims imported", 4, r.imported);
        eq("duplicates", 2, r.duplicates);
        eq("invalid", 7, r.invalid);
        eq("PENDING claim marks its item CLAIMED", Item.Status.CLAIMED, found.getStatus());
        eq("APPROVED claim marks its item RETURNED", Item.Status.RETURNED, found2.getStatus());
        eq("claim time is kept from the file", LocalDateTime.parse("2025-03-01T10:15:30"), s.claims().get("C0001").getSubmittedAt());
        check("REJECTED claim does not block a new claim on the same item", s.claims().containsKey("C0012") && found3.getStatus() == Item.Status.CLAIMED);
        // claims export -> import round trip
        Path out = tmp.resolve("claims-out.csv");
        eq("claims export row count", 4, CsvManager.exportClaims(s, out));
        DataStore t = newStore();
        t.addUser(new User("U003", "Mia", "mia@example.com", "pass0000", false));
        t.addItem(item("I0001", "U002", "Keys", "Keys", "", "Gate", TODAY.minusDays(3), Item.Type.FOUND));
        t.addItem(item("I0002", "U002", "Bag", "Bags", "", "Gate", TODAY.minusDays(3), Item.Type.FOUND));
        t.addItem(item("I0003", "U002", "Pen", "Misc", "", "Gate", TODAY.minusDays(3), Item.Type.FOUND));
        capture(() -> eq("claims round trip", 4, CsvManager.importClaims(t, out).imported));
        eq("round trip keeps the proof text", "has a red tag", t.claims().get("C0001").getProof());
    }

    // ================================================================== 8
    static void testMatching() throws Exception {
        Item lost = item("I1", "U001", "Black Wallet", "Accessories", "with ID card", "Library", TODAY.minusDays(2), Item.Type.LOST);
        Item foundSame = item("I2", "U002", "wallet", "accessories", "", "Library desk", TODAY.minusDays(1), Item.Type.FOUND);
        Item foundOtherCat = item("I3", "U002", "wallet", "Bags", "", "Library", TODAY, Item.Type.FOUND);
        Item lostToo = item("I4", "U002", "wallet", "Accessories", "", "Library", TODAY, Item.Type.LOST);
        check("existing rule: same category + name overlap matches (both directions)", lost.matches(foundSame) && foundSame.matches(lost));
        check("existing rule: different category does not match", !lost.matches(foundOtherCat));
        check("existing rule: two LOST reports never match", !lost.matches(lostToo));
        foundSame.setStatus(Item.Status.CLAIMED);
        check("existing rule: non-OPEN report never matches", !lost.matches(foundSame));
        foundSame.setStatus(Item.Status.OPEN);

        Item weak = item("I5", "U002", "Umbrella", "Accessories", "", "Gym", TODAY.minusDays(80), Item.Type.FOUND);
        List<MatchingService.ScoredMatch> ranked = MatchingService.rankMatches(lost, List.of(weak, foundSame, foundOtherCat, lostToo, lost));
        check("ranking lists the best match first", !ranked.isEmpty() && ranked.get(0).item().getId().equals("I2"));
        check("ranking skips same-type reports and the report itself", ranked.stream().noneMatch(m -> m.item().getId().equals("I4") || m.item().getId().equals("I1")));
        check("scores are sorted high to low", ranked.stream().map(MatchingService.ScoredMatch::score).sorted(Comparator.reverseOrder()).toList()
                .equals(ranked.stream().map(MatchingService.ScoredMatch::score).toList()));

        // background thread end to end
        DataStore s = newStore();
        NotificationCenter center = new NotificationCenter();
        MatchingService service = new MatchingService(s, center);
        Thread consumer = new Thread(center, "notif"); consumer.setDaemon(true);
        Thread worker = new Thread(service, "match"); worker.setDaemon(true);
        String console = capture(() -> {
            consumer.start(); worker.start();
            s.addItem(item("I0001", "U001", "Black Wallet", "Accessories", "", "Library", TODAY.minusDays(2), Item.Type.LOST));
            long start = System.nanoTime();
            s.addItem(item("I0002", "U002", "Wallet", "Accessories", "", "Canteen", TODAY.minusDays(1), Item.Type.FOUND));
            long deadline = System.currentTimeMillis() + 5000;
            while ((s.noticesFor("U001").isEmpty() || s.noticesFor("U002").isEmpty()) && System.currentTimeMillis() < deadline) Thread.sleep(20);
            long ms = (System.nanoTime() - start) / 1_000_000;
            check("the matching thread found the match within a moment (" + ms + " ms)", ms < 2500);
            Thread.sleep(200);
        });
        check("both owners got a personal notice", s.noticesFor("U001").size() >= 1 && s.noticesFor("U002").size() >= 1);
        check("notice text names the other report", s.noticesFor("U001").get(0).getMessage().contains("I0002"));
        check("console notification was printed by the consumer thread", console.contains("[BACKGROUND NOTIFICATION] Possible match: Wallet (I0002)"));
        s.addItem(item("I0003", "U001", "Laptop", "Electronics", "", "Lab", TODAY, Item.Type.LOST));
        Thread.sleep(300);
        check("no false notice for an unrelated item", s.noticesFor("U001").stream().noneMatch(n -> n.getMessage().contains("I0003")));
        service.shutdown(); center.shutdown(); worker.interrupt(); consumer.interrupt();
        worker.join(2000); consumer.join(2000);
        check("both background threads stop on shutdown", !worker.isAlive() && !consumer.isAlive());
    }

    // ================================================================== 9
    static void testConcurrency() throws Exception {
        useDataFile("concurrent.ser");
        DataStore s = newStore();
        final int threads = 8, perThread = 250;
        ExecutorService pool = Executors.newFixedThreadPool(threads + 2);
        List<Future<?>> futures = new ArrayList<>();
        AtomicInteger errors = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                try {
                    go.await();
                    for (int i = 0; i < perThread; i++) {
                        String id = String.format("I%d%03d", tid, i);
                        Item it = item(id, "U001", "Thing " + id, "Cat" + (i % 5), "", "Place" + (i % 7), TODAY.minusDays(i % 30), Item.Type.values()[i % 2]);
                        synchronized (s) { s.addItem(it); }
                        s.addNotice("U001", "n" + id);
                        s.rememberSearch("s" + (i % 20));
                        if (i % 50 == 0) s.updateItem(it, "Renamed " + id, "Cat", "", "Place", TODAY.minusDays(i % 11));
                    }
                } catch (Throwable e) { errors.incrementAndGet(); e.printStackTrace(); }
            }));
        }
        futures.add(pool.submit(() -> {            // saver: serializes the store while it is being changed
            try { go.await(); for (int i = 0; i < 30; i++) { PersistenceManager.save(s); Thread.sleep(5); } }
            catch (Throwable e) { errors.incrementAndGet(); e.printStackTrace(); }
        }));
        futures.add(pool.submit(() -> {            // reader: takes snapshots while data is changing
            try { go.await(); for (int i = 0; i < 300; i++) { s.snapshotItems().size(); s.snapshotClaims(); s.unreadCount("U001"); } }
            catch (Throwable e) { errors.incrementAndGet(); e.printStackTrace(); }
        }));
        go.countDown();
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();
        eq("no thread threw an exception (including ConcurrentModificationException during save)", 0, errors.get());
        eq("all " + threads * perThread + " items were added without loss", threads * perThread, s.items().size());
        eq("history list has the same size", threads * perThread, s.itemHistory().size());
        eq("sorted set has the same size", threads * perThread, s.sortedItems().size());
        eq("queue has one task per add plus one per update", threads * perThread + threads * (perThread / 50), s.pendingTaskIds().size());
        eq("all notices were kept", threads * perThread, s.noticesFor("U001").size());
        int indexed = 0;
        for (int d = 0; d < 40; d++) indexed += s.itemsOn(TODAY.minusDays(d)).size();
        eq("date index agrees with the item list", s.items().size(), indexed);
        check("final save works", PersistenceManager.save(s));
        eq("saved file contains everything", threads * perThread, PersistenceManager.load().items().size());

        // lost-update check: many threads claim the same item through the same guarded step the app uses
        DataStore c = newStore();
        Item target = item("I9000", "U002", "Keys", "Keys", "", "Gate", TODAY, Item.Type.FOUND);
        c.addItem(target);
        AtomicInteger winners = new AtomicInteger();
        ExecutorService pool2 = Executors.newFixedThreadPool(16);
        CountDownLatch go2 = new CountDownLatch(1);
        List<Future<?>> f2 = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            final int n = i;
            f2.add(pool2.submit(() -> {
                try { go2.await(); } catch (InterruptedException e) { return; }
                synchronized (c) {
                    if (target.getStatus() == Item.Status.OPEN) { c.addClaim(new Claim("C" + n, "I9000", "U001", "p")); target.setStatus(Item.Status.CLAIMED); winners.incrementAndGet(); }
                }
            }));
        }
        go2.countDown();
        for (Future<?> f : f2) f.get(10, TimeUnit.SECONDS);
        pool2.shutdown();
        eq("only one of 16 simultaneous claims wins the item", 1, winners.get());
        eq("exactly one claim stored", 1, c.claims().size());
    }

    // ================================================================== 10
    static void testReport() {
        List<Item> items = new ArrayList<>();
        Item f1 = item("I1", "U001", "Keys", "Keys", "", "Library", TODAY.minusDays(40), Item.Type.FOUND);
        Item f2 = item("I2", "U001", "Bag", "Bags", "", "Library", TODAY.minusDays(2), Item.Type.FOUND);
        Item f3 = item("I3", "U001", "Pen", "Misc", "", "Canteen", TODAY.minusDays(5), Item.Type.FOUND);
        Item l1 = item("I4", "U002", "Keys", "Keys", "", "Library", TODAY.minusDays(35), Item.Type.LOST);
        f2.setStatus(Item.Status.RETURNED);
        f3.setStatus(Item.Status.CLAIMED);
        items.addAll(List.of(f1, f2, f3, l1));
        eq("recovery rate = returned FOUND / all FOUND (1 of 3)", String.format("%.2f", 100.0 / 3), String.format("%.2f", ReportService.recoveryRate(items)));
        eq("recovery rate with no found items is 0", 0.0, ReportService.recoveryRate(List.of(l1)));
        eq("items open for 30+ days", List.of("I1", "I4"), ReportService.staleOpenItems(items, 30, TODAY).stream().map(Item::getId).sorted().toList());
        eq("count by type", Map.of("FOUND", 3L, "LOST", 1L), ReportService.countBy(items, i -> i.getType().name()));
        eq("top locations are sorted by count", "library", ReportService.topCounts(items, i -> i.getLocation().toLowerCase(), 5).get(0).getKey());
        DataStore s = newStore();
        items.forEach(s::addItem);
        s.addClaim(new Claim("C1", "I3", "U002", "p"));
        String report = ReportService.generate(s);
        check("report has all sections", report.contains("-- Overview --") && report.contains("-- Claims --") && report.contains("-- Top categories --") && report.contains("-- Top locations --"));
        check("report shows the numbers", report.contains("Registered students : 2") && report.contains("Total reports       : 4") && report.contains("Recovery rate       : 33.3%"));
        check("report on an empty store works", ReportService.generate(newStore()).contains("(no reports yet)"));
    }

    // ================================================================== 11  (MySQL, simulated server)
    static void configureJdbc(boolean enabled) {
        System.setProperty("lostlink.jdbc", String.valueOf(enabled));
        System.setProperty("lostlink.db.user", "root");
        System.setProperty("lostlink.db.name", "lostlink_db");
        System.setProperty("lostlink.db.password", "");
        System.setProperty("lostlink.db.serverUrl", "jdbc:mysql://localhost:3306/");
    }
    static void testJdbcConnection() throws Exception {
        FakeMySql.reset();
        configureJdbc(false);
        String out = capture(() -> check("initialize() with JDBC disabled returns false", !JdbcHistoryManager.initialize()));
        check("disabled message is printed and file storage stays active", out.contains("MySQL history is disabled"));
        check("repository calls do nothing when MySQL is disabled", !JdbcRepository.saveItem(item("I1", "U001", "A", "B", "", "C", TODAY, Item.Type.LOST)));
        check("a disabled MySQL does not create a 'sync needed' flag", !JdbcHistoryManager.needsSync());

        configureJdbc(true);
        System.setProperty("lostlink.db.user", "wrong");
        out = capture(() -> check("wrong password: initialize() returns false instead of crashing", !JdbcHistoryManager.initialize()));
        check("friendly 'access denied' message", out.contains("Access denied") && out.contains("code=1045"));
        check("app knows MySQL is not available", !JdbcHistoryManager.isAvailable());
        capture(() -> {
            check("recordEvent is silent and safe when not connected", true);
            JdbcHistoryManager.recordEvent("X", "Y", "Z");
        });
        System.setProperty("lostlink.db.user", "root");

        FakeMySql.reset(); configureJdbc(true);
        FakeMySql.failConnectAlways = true;
        out = capture(() -> check("server down: initialize() returns false", !JdbcHistoryManager.initialize()));
        check("message says the server cannot be reached", out.contains("Cannot reach the MySQL server") && out.contains("File storage will continue"));
        FakeMySql.failConnectAlways = false;

        FakeMySql.reset(); configureJdbc(true);
        System.setProperty("lostlink.db.name", "bad name; DROP");
        out = capture(() -> check("invalid database name is refused", !JdbcHistoryManager.initialize()));
        check("reason shown", out.contains("letters, numbers and underscores"));

        FakeMySql.reset(); configureJdbc(true);
        System.setProperty("lostlink.db.name", "missing_db");
        out = capture(() -> check("first start: missing database is created automatically", JdbcHistoryManager.initialize()));
        check("CREATE DATABASE was executed with a back-quoted name", FakeMySql.sqlLog.stream().anyMatch(q -> q.startsWith("CREATE DATABASE IF NOT EXISTS `missing_db`")));

        FakeMySql.reset(); configureJdbc(true);
        out = capture(() -> check("normal start succeeds", JdbcHistoryManager.initialize()));
        check("success message names the (unchanged) database", out.contains("MySQL connected") && out.contains("lostlink_db"));
        check("all 4 tables are created if missing", FakeMySql.sqlLog.stream().filter(q -> q.startsWith("CREATE TABLE IF NOT EXISTS")).count() == 4);
        check("existing activity_history table definition is kept", FakeMySql.sqlLog.stream().anyMatch(q -> q.startsWith("CREATE TABLE IF NOT EXISTS activity_history")));

        // retry of a short network problem
        int before = FakeMySql.connectionsOpened;
        FakeMySql.failConnectTimes = 1;
        capture(() -> check("one short network failure is retried and the save succeeds", JdbcRepository.saveUser(new User("ADMIN", "A", "a@x.com", "pass", true))));
        check("a connection was opened after the retry", FakeMySql.connectionsOpened == before + 1);
        FakeMySql.failConnectTimes = 0;

        // describe()
        check("describe: 1062", JdbcHistoryManager.describe(new SQLException("x", "23000", 1062)).contains("already exists"));
        check("describe: 1452", JdbcHistoryManager.describe(new SQLException("x", "23000", 1452)).contains("full sync"));
        check("describe: 1146", JdbcHistoryManager.describe(new SQLException("x", "42S02", 1146)).contains("table is missing"));
        check("describe: connection state 08xxx", JdbcHistoryManager.describe(new SQLException("x", "08S01", 0)).contains("Cannot reach"));
        check("describe: unknown error keeps the server message", JdbcHistoryManager.describe(new SQLException("boom", "HY000", 7)).startsWith("boom"));
    }

    static DataStore jdbcStore() throws Exception {
        FakeMySql.reset(); configureJdbc(true);
        capture(() -> JdbcHistoryManager.initialize());
        JdbcHistoryManager.clearUnsynced();
        return newStore();
    }

    // ================================================================== 12
    static void testJdbcCrud() throws Exception {
        DataStore s = jdbcStore();
        User u1 = s.users().get("U001"), u2 = s.users().get("U002");
        check("CREATE user", JdbcRepository.saveUser(u1) && JdbcRepository.saveUser(u2) && JdbcRepository.saveUser(s.users().get("ADMIN")));
        eq("3 users stored", 3, FakeMySql.count("users"));
        eq("user row has the hash, not the plain password", u1.getPassword(), FakeMySql.row("users", "U001").get("password_hash"));
        check("password is never stored in plain text", !FakeMySql.row("users", "U001").get("password_hash").equals("pass1234"));
        eq("admin flag stored", true, FakeMySql.row("users", "ADMIN").get("is_admin"));
        User renamed = new User("U001", "Asha K", "asha@example.com", "x1234", false);
        JdbcRepository.saveUser(renamed);
        eq("saving the same id again UPDATES (upsert), no duplicate", 3, FakeMySql.count("users"));
        eq("updated name stored", "Asha K", FakeMySql.row("users", "U001").get("name"));
        String out = capture(() -> check("duplicate e-mail for another user is refused", !JdbcRepository.saveUser(new User("U777", "Dup", "ASHA@example.com", "pw1234", false))));
        check("friendly message for error 1062", out.contains("already exists") && out.contains("code=1062"));
        check("failed write sets the 'sync needed' flag", JdbcHistoryManager.needsSync());
        JdbcHistoryManager.clearUnsynced();

        Item it = item("I0001", "U001", "Black wallet", "Accessories", "leather, 2 cards", "Library", LocalDate.of(2025, 3, 9), Item.Type.LOST);
        check("CREATE item", JdbcRepository.saveItem(it));
        Map<String, Object> row = FakeMySql.row("items", "I0001");
        check("item row has all columns bound in the right order",
                row.get("owner_id").equals("U001") && row.get("name").equals("Black wallet") && row.get("category").equals("Accessories")
                        && row.get("description").equals("leather, 2 cards") && row.get("location").equals("Library")
                        && row.get("item_date").equals(java.sql.Date.valueOf("2025-03-09")) && row.get("item_type").equals("LOST") && row.get("status").equals("OPEN"));
        Item read = JdbcRepository.findItem("I0001");
        check("READ one item (ResultSet -> object mapping)", read != null && read.getName().equals("Black wallet") && read.getDate().equals(LocalDate.of(2025, 3, 9))
                && read.getType() == Item.Type.LOST && read.getStatus() == Item.Status.OPEN);
        check("READ of a missing item returns null", JdbcRepository.findItem("NOPE") == null);

        it.setStatus(Item.Status.CLAIMED);
        eq("UPDATE status affects exactly 1 row", 1, JdbcRepository.updateItemStatus("I0001", Item.Status.RETURNED));
        eq("status changed in MySQL", "RETURNED", FakeMySql.row("items", "I0001").get("status"));
        eq("UPDATE of an unknown id affects 0 rows", 0, JdbcRepository.updateItemStatus("NOPE", Item.Status.OPEN));
        JdbcRepository.saveItem(it);
        eq("full item update through upsert", "CLAIMED", FakeMySql.row("items", "I0001").get("status"));
        eq("still one item row", 1, FakeMySql.count("items"));

        Claim cl = new Claim("C0001", "I0001", "U002", "serial 1234", LocalDateTime.of(2025, 3, 10, 12, 30, 15), Claim.Status.PENDING);
        check("CREATE claim", JdbcRepository.saveClaim(cl));
        eq("claim time stored", Timestamp(LocalDateTime.of(2025, 3, 10, 12, 30, 15)), FakeMySql.row("claims", "C0001").get("submitted_at"));
        eq("DELETE item removes 1 row", 1, JdbcRepository.deleteItem("I0001"));
        eq("claims of the deleted item are removed by ON DELETE CASCADE", 0, FakeMySql.count("claims"));
        eq("DELETE of an unknown id removes 0 rows", 0, JdbcRepository.deleteItem("I0001"));

        // SQL injection resistance: values only ever travel as bound parameters
        String evil = "x'); DROP TABLE items; --";
        Item inj = item("I0002", "U001", evil, "Cat", "' OR '1'='1", "Loc", TODAY, Item.Type.FOUND);
        FakeMySql.sqlLog.clear();
        check("hostile text is stored as plain data", JdbcRepository.saveItem(inj) && evil.equals(FakeMySql.row("items", "I0002").get("name")));
        check("hostile text never appears inside any SQL statement text", FakeMySql.sqlLog.stream().noneMatch(q -> q.contains("DROP") || q.contains("1'='1")));
        check("the items table still exists", FakeMySql.count("items") == 1);
        capture(() -> eq("search with an injection attempt finds nothing", 0, JdbcRepository.search("' OR '1'='1", "", "").size()));
        check("all SQL that carries values uses ? placeholders", FakeMySql.sqlLog.stream().filter(q -> q.startsWith("INSERT INTO items") || q.startsWith("UPDATE") || q.startsWith("DELETE FROM items")).allMatch(q -> q.contains("?")));

        // too-long legacy values are clipped instead of breaking the whole sync
        Item longName = item("I0003", "U001", "N".repeat(300), "C".repeat(80), "", "L".repeat(150), TODAY, Item.Type.LOST);
        check("over-long values from old data are clipped to the column size", JdbcRepository.saveItem(longName)
                && ((String) FakeMySql.row("items", "I0003").get("name")).length() == 100);
        check("owner that is not in MySQL is refused (foreign key) without crashing",
                !silently(() -> JdbcRepository.saveItem(item("I0004", "U404", "A", "B", "", "C", TODAY, Item.Type.LOST))));
        check("... and a sync is requested", JdbcHistoryManager.needsSync());
        JdbcHistoryManager.clearUnsynced();
    }
    static java.sql.Timestamp Timestamp(LocalDateTime t) { return java.sql.Timestamp.valueOf(t); }
    static boolean silently(java.util.concurrent.Callable<Boolean> c) throws Exception {
        boolean[] result = new boolean[1];
        capture(() -> { try { result[0] = c.call(); } catch (Exception e) { throw e; } });
        return result[0];
    }

    // ================================================================== 13
    static void testJdbcTransactions() throws Exception {
        DataStore s = jdbcStore();
        Item found = item("I0001", "U002", "Keys", "Keys", "", "Gate", TODAY, Item.Type.FOUND);
        Item lost = item("I0002", "U001", "Keys", "Keys", "", "Gate", TODAY, Item.Type.LOST);
        s.addItem(found); s.addItem(lost);
        s.users().values().forEach(JdbcRepository::saveUser);
        JdbcRepository.saveItem(found); JdbcRepository.saveItem(lost);
        Claim claim = new Claim("C0001", "I0001", "U001", "tag");
        s.addClaim(claim);

        // approving a claim changes 3 rows; a failure in the last step must undo the first two
        found.setStatus(Item.Status.RETURNED); lost.setStatus(Item.Status.RETURNED); claim.setStatus(Claim.Status.APPROVED);
        int rollbacksBefore = FakeMySql.rollbacks, commitsBefore = FakeMySql.commits;
        FakeMySql.failOnSql = "INSERT INTO claims";
        String out = capture(() -> check("failure in the last step makes the whole operation fail", !JdbcRepository.saveItemsAndClaim(List.of(lost, found), claim)));
        FakeMySql.failOnSql = null;
        check("ROLLBACK was executed", FakeMySql.rollbacks == rollbacksBefore + 1 && FakeMySql.commits == commitsBefore);
        eq("item 1 was NOT changed in MySQL (rolled back)", "OPEN", FakeMySql.row("items", "I0001").get("status"));
        eq("item 2 was NOT changed in MySQL (rolled back)", "OPEN", FakeMySql.row("items", "I0002").get("status"));
        eq("claim was not stored", 0, FakeMySql.count("claims"));
        check("user sees a warning and a sync is pending", out.contains("Warning: MySQL could not save claim C0001") && JdbcHistoryManager.needsSync());

        // the background retry repairs everything in one go
        capture(() -> JdbcRepository.syncIfNeeded(s));
        check("syncIfNeeded repaired MySQL", !JdbcHistoryManager.needsSync()
                && FakeMySql.row("items", "I0001").get("status").equals("RETURNED") && FakeMySql.row("claims", "C0001").get("status").equals("APPROVED"));
        check("COMMIT was executed for the successful sync", FakeMySql.commits > commitsBefore);

        // successful transaction
        found.setStatus(Item.Status.OPEN); lost.setStatus(Item.Status.OPEN); claim.setStatus(Claim.Status.REJECTED);
        int c0 = FakeMySql.commits;
        check("saveItemsAndClaim commits when all steps work", JdbcRepository.saveItemsAndClaim(List.of(found, lost), claim) && FakeMySql.commits == c0 + 1);
        eq("rejected claim stored", "REJECTED", FakeMySql.row("claims", "C0001").get("status"));

        // MySQL goes away while the app is running
        FakeMySql.failConnectAlways = true;
        out = capture(() -> {
            check("saveItem while MySQL is down returns false (no exception)", !JdbcRepository.saveItem(found));
            check("findItem while MySQL is down returns null", JdbcRepository.findItem("I0001") == null);
            check("search while MySQL is down returns an empty list", JdbcRepository.search("", "", "").isEmpty());
            check("counts while MySQL is down return null", JdbcRepository.countRows() == null);
            check("history write while MySQL is down does not throw", noThrow(() -> JdbcHistoryManager.recordEvent("T", "R", "d")));
            check("sync while MySQL is down reports failure", !JdbcRepository.syncAll(s).ok());
        });
        check("warnings were printed with the friendly reason", out.contains("Cannot reach the MySQL server"));
        check("the app remembers that a sync is needed", JdbcHistoryManager.needsSync());
        FakeMySql.failConnectAlways = false;
        capture(() -> JdbcRepository.syncIfNeeded(s));
        check("after MySQL is back, the pending sync runs and clears the flag", !JdbcHistoryManager.needsSync());

        // syncAll in one transaction: a bad row must roll back everything
        DataStore bad = newStore();
        bad.addItem(item("I7001", "U001", "Good", "C", "", "L", TODAY, Item.Type.LOST));
        bad.addItem(item("I7002", "U002", "Good2", "C", "", "L", TODAY, Item.Type.LOST));
        bad.items().get("I7002").setStatus(Item.Status.OPEN);
        FakeMySql.reset(); configureJdbc(true); capture(() -> JdbcHistoryManager.initialize());
        bad.users().remove("U002");                 // owner of I7002 is now unknown -> foreign key error inside the batch
        out = capture(() -> check("sync with a broken record fails as a whole", !JdbcRepository.syncAll(bad).ok()));
        eq("nothing was written (full rollback)", 0, FakeMySql.count("items") + FakeMySql.count("users"));
        check("error explains the foreign key problem", out.contains("code=1452"));
    }
    static boolean noThrow(Runnable r) { try { r.run(); return true; } catch (Throwable t) { return false; } }

    // ================================================================== 14
    static void testJdbcIntegration() throws Exception {
        DataStore s = jdbcStore();
        s.addUser(new User("U003", "Mia", "mia@example.com", "pass0000", false));
        for (int i = 1; i <= 450; i++)
            s.addItem(item(String.format("I%04d", i), i % 2 == 0 ? "U001" : "U002", i == 5 ? "100% cotton" : i == 6 ? "100X cotton" : "Item " + i,
                    "Cat" + (i % 3), "desc", i % 5 == 0 ? "Library" : "Canteen", TODAY.minusDays(i % 40), i % 2 == 0 ? Item.Type.LOST : Item.Type.FOUND));
        s.items().get("I0001").setStatus(Item.Status.CLAIMED);
        s.addClaim(new Claim("C0001", "I0001", "U001", "proof one", LocalDateTime.of(2025, 5, 5, 8, 0), Claim.Status.PENDING));
        JdbcRepository.SyncResult r = JdbcRepository.syncAll(s);
        check("syncAll succeeded (450 items = 3 batches)", r.ok() && r.users() == 4 && r.items() == 450 && r.claims() == 1);
        eq("all items are in MySQL", 450, FakeMySql.count("items"));
        long[] counts = JdbcRepository.countRows();
        check("countRows agrees", counts != null && counts[0] == 4 && counts[1] == 450 && counts[2] == 1);
        r = JdbcRepository.syncAll(s);
        check("syncAll twice does not create duplicates", r.ok() && FakeMySql.count("items") == 450 && FakeMySql.count("users") == 4);
        s.items().remove("I0450");
        JdbcRepository.syncAll(s);
        eq("syncAll never deletes from MySQL (an empty/lost local store cannot wipe the database)", 450, FakeMySql.count("items"));
        JdbcRepository.syncAll(new DataStore());
        eq("syncing an EMPTY store changes nothing", 450, FakeMySql.count("items"));

        // restore into an empty store (as if lostlink-data.ser was lost)
        DataStore empty = new DataStore();
        JdbcRepository.RestoreResult rr = JdbcRepository.restoreMissing(empty);
        check("restore succeeded", rr.ok());
        eq("restored users", 4, rr.users());
        eq("restored items", 450, rr.items());
        eq("restored claims", 1, rr.claims());
        eq("restored item fields", "Item 7", empty.items().get("I0007").getName());
        eq("restored item status", Item.Status.CLAIMED, empty.items().get("I0001").getStatus());
        check("restored user can still log in with the original password", empty.users().get("U001").checkPassword("pass1234"));
        eq("restored claim time", LocalDateTime.of(2025, 5, 5, 8, 0), empty.claims().get("C0001").getSubmittedAt());
        eq("restore into an already complete store adds nothing", 0, JdbcRepository.restoreMissing(empty).items());
        // restore must not overwrite local changes
        empty.items().get("I0002").setStatus(Item.Status.RETURNED);
        JdbcRepository.restoreMissing(empty);
        eq("restore never overwrites a local record", Item.Status.RETURNED, empty.items().get("I0002").getStatus());
        // damaged row in MySQL is skipped, not fatal
        FakeMySql.row("items", "I0002").put("item_type", "WEIRD");
        DataStore partial = new DataStore();
        JdbcRepository.RestoreResult rr2 = JdbcRepository.restoreMissing(partial);
        check("a damaged MySQL row is skipped and counted", rr2.ok() && rr2.skipped() >= 1 && !partial.items().containsKey("I0002"));
        FakeMySql.row("items", "I0002").put("item_type", "LOST");

        // search
        List<Item> all = JdbcRepository.search("", "", "");
        eq("empty search returns at most 100 rows", 100, all.size());
        check("results are newest first", !all.get(0).getDate().isBefore(all.get(99).getDate()));
        List<Item> pct = JdbcRepository.search("%", "", "");
        eq("a % in the keyword is matched literally", List.of("I0005"), pct.stream().map(Item::getId).toList());
        eq("a _ in the keyword is matched literally (no item has one)", 0, JdbcRepository.search("_", "", "").size());
        List<Item> lib = JdbcRepository.search("LIBRARY", "OPEN", "found");
        check("keyword is case-insensitive and filters combine (status + type)", !lib.isEmpty() && lib.stream().allMatch(i -> i.getLocation().equals("Library")
                && i.getStatus() == Item.Status.OPEN && i.getType() == Item.Type.FOUND));
        check("search by status", JdbcRepository.search("", "CLAIMED", "").stream().allMatch(i -> i.getStatus() == Item.Status.CLAIMED));
        Map<String, Integer> byStatus = JdbcRepository.countItemsByStatus();
        check("GROUP BY counts", byStatus.get("OPEN") == 449 && byStatus.get("CLAIMED") == 1);

        // history
        capture(() -> {
            JdbcHistoryManager.recordEvent("ITEM_REPORTED", "I0001", "first");
            JdbcHistoryManager.recordEvent("CLAIM_APPROVED", "C0001", "second");
            JdbcHistoryManager.recordEvent("E".repeat(60), "R".repeat(50), "overlong event type and record id are clipped");
        });
        eq("3 events stored (long ones clipped, not rejected)", 3L, JdbcHistoryManager.countEvents());
        String hist = capture(JdbcHistoryManager::showHistory);
        check("showHistory lists newest first with typed columns", hist.contains("#2 | CLAIM_APPROVED | C0001 | second") && hist.indexOf("#2 ") < hist.indexOf("#1 "));
        String filtered = capture(() -> JdbcHistoryManager.showHistory("claim_approved", 10));
        check("history can be filtered by event type", filtered.contains("CLAIM_APPROVED") && !filtered.contains("ITEM_REPORTED"));
        eq("purge with nothing old deletes 0 rows", 0, JdbcHistoryManager.purgeHistoryOlderThan(1));
        FakeMySql.tables.get("activity_history").values().iterator().next()
                .put("event_time", java.sql.Timestamp.valueOf(LocalDateTime.now().minusDays(10)));
        eq("purge deletes only the old row", 1, JdbcHistoryManager.purgeHistoryOlderThan(5));
        eq("2 events remain", 2L, JdbcHistoryManager.countEvents());
        eq("purge refuses days < 1", -1, capture0(() -> JdbcHistoryManager.purgeHistoryOlderThan(0)));

        // metadata
        String info = capture(JdbcRepository::printDatabaseInfo);
        check("DatabaseMetaData is shown", info.contains("Product : MySQL") && info.contains("Driver  : FakeMySql"));
        check("ResultSetMetaData shows the tables and columns", info.contains("Table items [10 columns]") && info.contains("item_id (VARCHAR)") && info.contains("Table activity_history [5 columns]"));
        check("row counts are shown", info.contains("users=4, items=450, claims=1"));
    }
    static int capture0(java.util.concurrent.Callable<Integer> c) throws Exception {
        int[] r = new int[1];
        capture(() -> r[0] = c.call());
        return r[0];
    }
}
