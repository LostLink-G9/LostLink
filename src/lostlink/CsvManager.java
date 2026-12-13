package lostlink;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Supplier;


public final class CsvManager {

    public static final String ITEMS_FILE = "lostlink-items.csv";
    public static final String CLAIMS_FILE = "lostlink-claims.csv";
    static final String ITEMS_HEADER = "id,ownerId,name,category,description,location,date,type,status";
    static final String CLAIMS_HEADER = "id,itemId,claimantId,proof,status,submittedAt";
    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    private static final int MAX_MESSAGES_ON_SCREEN = 10;

    private CsvManager() { }

    /** What an import did. */
    public static final class ImportResult {
        public int imported, duplicates, invalid;
        public boolean fileProblem;                       // the whole file could not be used
        public Path rejectedFile;                         // where skipped rows were saved (null if none)
        public final List<String> messages = new ArrayList<>();
        public final List<Item> importedItems = new ArrayList<>();
        public final List<Claim> importedClaims = new ArrayList<>();
    }

    // =====================================================================
    // EXPORT
    // =====================================================================

    /** Exports all items to the default file. Returns the number of rows written, or -1 on failure. */
    public static int exportItems(DataStore store) { return exportItems(store, Paths.get(ITEMS_FILE)); }

    public static int exportItems(DataStore store, Path file) {
        List<String> lines = new ArrayList<>();
        lines.add(ITEMS_HEADER);
        for (Item item : store.snapshotItems()) {
            lines.add(toCsvRow(new String[] {
                    item.getId(), item.getOwnerId(), item.getName(), item.getCategory(),
                    item.getDescription(), item.getLocation(), item.getDate().toString(),
                    item.getType().name(), item.getStatus().name() }));
        }
        return writeAtomically(file, lines, "Items");
    }

    /** Exports all claims to the default file. Returns the number of rows written, or -1 on failure. */
    public static int exportClaims(DataStore store) { return exportClaims(store, Paths.get(CLAIMS_FILE)); }

    public static int exportClaims(DataStore store, Path file) {
        List<String> lines = new ArrayList<>();
        lines.add(CLAIMS_HEADER);
        for (Claim claim : store.snapshotClaims()) {
            lines.add(toCsvRow(new String[] {
                    claim.getId(), claim.getItemId(), claim.getClaimantId(), claim.getProof(),
                    claim.getStatus().name(), claim.getSubmittedAt().toString() }));
        }
        return writeAtomically(file, lines, "Claims");
    }

    /** Writes to a temporary file first, then swaps it in, so a failed export never destroys an older good file. */
    private static int writeAtomically(Path file, List<String> lines, String label) {
        Path temp = null;
        try {
            Path absolute = file.toAbsolutePath();
            Path dir = absolute.getParent();
            Files.createDirectories(dir);
            temp = Files.createTempFile(dir, "lostlink-export-", ".tmp");
            try (BufferedWriter writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                for (String line : lines) { writer.write(line); writer.newLine(); }
            }
            try { Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING); }
            System.out.println(label + " exported successfully: " + file + " (" + (lines.size() - 1) + " rows)");
            return lines.size() - 1;
        } catch (IOException | RuntimeException e) {
            System.out.println("Export failed: " + e.getMessage());
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
            return -1;
        }
    }

    // =====================================================================
    // IMPORT: ITEMS
    // =====================================================================

    /** Original entry point: imports lostlink-items.csv from the project folder and returns how many rows were imported. */
    public static int importItems(DataStore store) {
        ImportResult result = importItems(store, Paths.get(ITEMS_FILE), null);
        if (result.imported > 0) PersistenceManager.save(store);
        return result.imported;
    }

    /**
     * Imports items. An empty id column is allowed when an idGenerator is supplied (new IDs are created).
     */
    public static ImportResult importItems(DataStore store, Path file, Supplier<String> idGenerator) {
        ImportResult result = new ImportResult();
        List<Record> records = readRecords(file, ITEMS_HEADER, result);
        if (records == null) { printSummary("items", file, result); return result; }

        List<String[]> rejected = new ArrayList<>();
        synchronized (store) {   // the whole import is one consistent step
            Map<String, String> contentKeys = new HashMap<>();   // content key -> item id (to spot repeated rows)
            for (Item existing : store.items().values()) contentKeys.put(itemKey(existing), existing.getId());

            for (Record rec : records) {
                try {
                    if (rec.error != null) throw new RowProblem(rec.error, false);
                    List<String> f = rec.fields;
                    if (f.size() != 9) throw new RowProblem("Expected 9 columns but found " + f.size(), false);

                    String id = f.get(0).trim().toUpperCase();
                    String ownerId = resolveUserId(store, f.get(1));
                    String name, category, description, location;
                    LocalDate date; Item.Type type; Item.Status status;
                    try {
                        name = Validator.text("Name", f.get(2), 1, 100);
                        category = Validator.text("Category", f.get(3), 1, 50);
                        description = Validator.text("Description", f.get(4), 0, 500);
                        location = Validator.text("Location", f.get(5), 1, 100);
                        date = Validator.reportDate(parseDate(f.get(6)));
                        type = parseEnum(Item.Type.class, "type", f.get(7), null);
                        status = parseEnum(Item.Status.class, "status", f.get(8), Item.Status.OPEN);
                    } catch (IllegalArgumentException e) { throw new RowProblem(e.getMessage(), false); }
                    if (ownerId == null) throw new RowProblem("Owner '" + f.get(1).trim() + "' does not exist", false);

                    if (id.isEmpty()) {
                        if (idGenerator == null) throw new RowProblem("Item id is empty", false);
                        do { id = idGenerator.get(); } while (store.items().containsKey(id));
                    } else {
                        try { id = Validator.recordId("Item id", id); }
                        catch (IllegalArgumentException e) { throw new RowProblem(e.getMessage(), false); }
                        if (store.items().containsKey(id)) throw new RowProblem("Duplicate item ID " + id + " (already exists)", true);
                    }
                    Item item = new Item(id, ownerId, name, category, description, location, date, type);
                    String key = itemKey(item);
                    String sameAs = contentKeys.get(key);
                    if (sameAs != null) throw new RowProblem("Same report as " + sameAs + " (same owner, type, name, category, place and date)", true);

                    item.setStatus(status);
                    store.addItem(item);
                    contentKeys.put(key, id);
                    result.importedItems.add(item);
                    result.imported++;
                } catch (RowProblem p) {
                    reject(result, rejected, rec, p);
                }
            }
        }
        finish("items", file, result, rejected);
        return result;
    }

    // =====================================================================
    // IMPORT: CLAIMS
    // =====================================================================

    /**
     * Imports claims. Rules: the item must exist and be a FOUND report, the claimant must exist and must not be
     * the finder, and an item can have only one active (PENDING or APPROVED) claim.
     * A PENDING claim marks its item CLAIMED, an APPROVED claim marks it RETURNED (same as the app does).
     */
    public static ImportResult importClaims(DataStore store, Path file) {
        ImportResult result = new ImportResult();
        List<Record> records = readRecords(file, CLAIMS_HEADER, result);
        if (records == null) { printSummary("claims", file, result); return result; }

        List<String[]> rejected = new ArrayList<>();
        synchronized (store) {
            for (Record rec : records) {
                try {
                    if (rec.error != null) throw new RowProblem(rec.error, false);
                    List<String> f = rec.fields;
                    if (f.size() != 6) throw new RowProblem("Expected 6 columns but found " + f.size(), false);

                    String id;
                    String proof; Claim.Status status; LocalDateTime submittedAt;
                    try {
                        id = Validator.recordId("Claim id", f.get(0));
                        proof = Validator.text("Proof", f.get(3), 1, 500);
                        status = parseEnum(Claim.Status.class, "status", f.get(4), Claim.Status.PENDING);
                        submittedAt = parseDateTime(f.get(5));
                    } catch (IllegalArgumentException e) { throw new RowProblem(e.getMessage(), false); }
                    if (submittedAt.isAfter(LocalDateTime.now().plusMinutes(5))) throw new RowProblem("submittedAt is in the future", false);

                    String itemId = f.get(1).trim().toUpperCase();
                    Item item = store.items().get(itemId);
                    if (item == null) throw new RowProblem("Item " + itemId + " does not exist", false);
                    if (item.getType() != Item.Type.FOUND) throw new RowProblem("Item " + itemId + " is not a FOUND report", false);
                    String claimantId = resolveUserId(store, f.get(2));
                    if (claimantId == null) throw new RowProblem("Claimant '" + f.get(2).trim() + "' does not exist", false);
                    if (claimantId.equals(item.getOwnerId())) throw new RowProblem("A finder cannot claim their own found report", false);

                    if (store.claims().containsKey(id)) throw new RowProblem("Duplicate claim ID " + id + " (already exists)", true);
                    for (Claim c : store.claims().values()) {
                        if (c.getItemId().equals(itemId) && c.getClaimantId().equals(claimantId) && c.getProof().equals(proof)
                                && c.getStatus() == status)
                            throw new RowProblem("Same claim as " + c.getId(), true);
                    }
                    if (status != Claim.Status.REJECTED) {
                        for (Claim c : store.claims().values()) {
                            if (c.getItemId().equals(itemId) && c.getStatus() != Claim.Status.REJECTED)
                                throw new RowProblem("Item " + itemId + " already has an active claim (" + c.getId() + ")", true);
                        }
                    }
                    Claim claim = new Claim(id, itemId, claimantId, proof, submittedAt, status);
                    store.addClaim(claim);
                    if (status == Claim.Status.PENDING && item.getStatus() == Item.Status.OPEN) item.setStatus(Item.Status.CLAIMED);
                    if (status == Claim.Status.APPROVED) item.setStatus(Item.Status.RETURNED);
                    result.importedClaims.add(claim);
                    result.importedItems.add(item);   // the item may have changed status
                    result.imported++;
                } catch (RowProblem p) {
                    reject(result, rejected, rec, p);
                }
            }
        }
        finish("claims", file, result, rejected);
        return result;
    }

    // =====================================================================
    // Import helpers
    // =====================================================================

    private static final class RowProblem extends Exception {
        private static final long serialVersionUID = 1L;
        final boolean duplicate;
        RowProblem(String message, boolean duplicate) { super(message); this.duplicate = duplicate; }
    }

    private static void reject(ImportResult result, List<String[]> rejected, Record rec, RowProblem p) {
        if (p.duplicate) result.duplicates++; else result.invalid++;
        result.messages.add("Line " + rec.line + " skipped" + (p.duplicate ? " (duplicate)" : "") + ": " + p.getMessage());
        rejected.add(new String[] { String.valueOf(rec.line), p.duplicate ? "DUPLICATE" : "INVALID", p.getMessage(),
                String.join(" | ", rec.fields) });
    }

    private static void finish(String label, Path file, ImportResult result, List<String[]> rejected) {
        if (!rejected.isEmpty()) {
            Path rejectedFile = file.toAbsolutePath().resolveSibling(file.getFileName() + ".rejected.csv");
            List<String> lines = new ArrayList<>();
            lines.add("line,kind,reason,row");
            for (String[] r : rejected) lines.add(toCsvRow(r));
            try {
                Files.write(rejectedFile, lines, StandardCharsets.UTF_8);
                result.rejectedFile = rejectedFile;
            } catch (IOException e) {
                result.messages.add("Could not write the rejected-rows file: " + e.getMessage());
            }
        }
        printSummary(label, file, result);
    }

    private static void printSummary(String label, Path file, ImportResult result) {
        int shown = 0;
        for (String message : result.messages) {
            if (shown++ >= MAX_MESSAGES_ON_SCREEN) {
                System.out.println("... and " + (result.messages.size() - MAX_MESSAGES_ON_SCREEN) + " more (see the rejected file).");
                break;
            }
            System.out.println(message);
        }
        if (result.fileProblem) return;
        System.out.println("\n--- IMPORT SUMMARY (" + label + ") ---");
        System.out.println("File: " + file);
        System.out.println("Imported: " + result.imported);
        System.out.println("Duplicates skipped: " + result.duplicates);
        System.out.println("Invalid rows skipped: " + result.invalid);
        System.out.println("Failed: " + (result.duplicates + result.invalid));
        if (result.rejectedFile != null) System.out.println("Skipped rows were saved to: " + result.rejectedFile);
    }

    private static String itemKey(Item i) {
        return String.join("|", i.getOwnerId(), i.getType().name(), i.getName(), i.getCategory(),
                i.getLocation(), i.getDate().toString()).toLowerCase();
    }

    private static String resolveUserId(DataStore store, String raw) {
        String id = raw.trim();
        if (store.users().containsKey(id)) return id;
        id = id.toUpperCase();
        return store.users().containsKey(id) ? id : null;
    }

    private static LocalDate parseDate(String raw) {
        try { return LocalDate.parse(raw.trim()); }
        catch (RuntimeException e) { throw new IllegalArgumentException("Date '" + raw.trim() + "' must use the format YYYY-MM-DD"); }
    }
    private static LocalDateTime parseDateTime(String raw) {
        try { return LocalDateTime.parse(raw.trim()); }
        catch (RuntimeException e) { throw new IllegalArgumentException("submittedAt '" + raw.trim() + "' must look like 2025-01-31T14:30:00"); }
    }
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String column, String raw, E blankDefault) {
        String value = raw.trim().toUpperCase();
        if (value.isEmpty() && blankDefault != null) return blankDefault;
        try { return Enum.valueOf(type, value); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid " + column + " '" + raw.trim() + "' (allowed: "
                    + Arrays.toString(type.getEnumConstants()) + ")");
        }
    }

    /** Reads, decodes and splits the file. Returns the data rows, or null (with result.fileProblem set) if the file is unusable. */
    private static List<Record> readRecords(Path file, String expectedHeader, ImportResult result) {
        result.fileProblem = true;
        if (!Files.isRegularFile(file)) {
            System.out.println("Import failed: file not found: " + file.toAbsolutePath());
            System.out.println("Place the CSV file there, or type another path.");
            return null;
        }
        String text;
        try {
            if (Files.size(file) > MAX_FILE_BYTES) { System.out.println("Import failed: file is larger than 10 MB."); return null; }
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (java.nio.charset.CharacterCodingException e) {
            System.out.println("Import failed: the file is not valid UTF-8 text. Save it as CSV UTF-8 and try again.");
            return null;
        } catch (IOException e) {
            System.out.println("Import failed: " + e.getMessage());
            return null;
        }
        if (text.startsWith("﻿")) text = text.substring(1);   // Excel adds this invisible marker
        List<Record> all = parse(text);
        all.removeIf(r -> r.error == null && r.fields.size() == 1 && r.fields.get(0).isBlank());   // blank lines
        if (all.isEmpty()) { System.out.println("CSV file is empty."); return null; }

        Record header = all.get(0);
        String actual = String.join(",", header.fields).replaceAll("\\s+", "").toLowerCase();
        if (header.error != null || !actual.equals(expectedHeader.toLowerCase())) {
            System.out.println("Invalid CSV header. Expected: " + expectedHeader);
            return null;
        }
        result.fileProblem = false;
        List<Record> rows = new ArrayList<>(all.subList(1, all.size()));
        for (Record r : rows) if (r.error == null) r.fields.replaceAll(CsvManager::unprotect);
        return rows;
    }

    // =====================================================================
    // CSV text handling
    // =====================================================================

    /** One CSV record with the line number where it started. A record can span several lines when a quoted value has line breaks. */
    static final class Record {
        final int line; final List<String> fields; final String error;
        Record(int line, List<String> fields, String error) { this.line = line; this.fields = fields; this.error = error; }
    }

    /** Splits CSV text into records. Handles quotes, commas and line breaks inside quotes, and \r\n line endings. */
    static List<Record> parse(String text) {
        List<Record> records = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false, afterQuote = false, rowActive = false;
        String error = null;
        int line = 1, startLine = 1, n = text.length();

        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (!rowActive && !inQuotes) {
                if (c == '\n') { line++; continue; }
                if (c == '\r') continue;
                rowActive = true; startLine = line;
            }
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && text.charAt(i + 1) == '"') { field.append('"'); i++; }
                    else { inQuotes = false; afterQuote = true; }
                } else {
                    if (c == '\n') line++;
                    field.append(c);
                }
                continue;
            }
            if (c == ',') { fields.add(field.toString()); field.setLength(0); afterQuote = false; continue; }
            if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') i++;
                fields.add(field.toString());
                records.add(new Record(startLine, fields, error));
                fields = new ArrayList<>(); field.setLength(0); error = null;
                afterQuote = false; rowActive = false; line++;
                continue;
            }
            if (c == '"' && field.length() == 0 && !afterQuote) { inQuotes = true; continue; }
            if (afterQuote && error == null) error = "Unexpected text after a closing quotation mark";
            field.append(c);
        }
        if (inQuotes) {
            records.add(new Record(startLine, new ArrayList<>(List.of(field.toString())), "Unclosed quotation mark"));
        } else if (rowActive) {
            fields.add(field.toString());
            records.add(new Record(startLine, fields, error));
        }
        return records;
    }

    private static boolean isFormulaStart(char c) { return c == '=' || c == '+' || c == '-' || c == '@'; }

    /**
     * Spreadsheet programs run text that starts with = + - or @ as a formula. On export such values get a leading
     * apostrophe so they stay plain text; import removes that single apostrophe again (so data round-trips exactly).
     */
    static String protect(String value) {
        return startsRisky(value) ? "'" + value : value;
    }
    static String unprotect(String value) {
        return value.startsWith("'") && startsRisky(value) ? value.substring(1) : value;
    }
    /** True when, after skipping any leading apostrophes, the text begins with = + - @ or a tab. */
    private static boolean startsRisky(String value) {
        int i = 0;
        while (i < value.length() && value.charAt(i) == '\'') i++;
        return i < value.length() && (isFormulaStart(value.charAt(i)) || value.charAt(i) == '\t');
    }

    /** Convert fields into a valid CSV row (every value quoted, quotes doubled). */
    static String toCsvRow(String[] values) {
        StringJoiner row = new StringJoiner(",");
        for (String value : values) {
            String safe = protect(value == null ? "" : value).replace("\"", "\"\"");
            row.add("\"" + safe + "\"");
        }
        return row.toString();
    }
}
