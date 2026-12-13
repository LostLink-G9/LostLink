package lostlink;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Statistics for the admin, built with the Stream API. The three report sections are calculated at the same
 * time by an ExecutorService (Callable tasks + Future.get), from a snapshot taken under the store lock.
 */
public final class ReportService {
    public static final int STALE_AFTER_DAYS = 30;

    private ReportService() { }

    public static String generate(DataStore store) {
        List<Item> items = store.snapshotItems();
        List<Claim> claims = store.snapshotClaims();
        int students = (int) store.snapshotUsers().stream().filter(u -> !u.isAdmin()).count();

        ExecutorService pool = Executors.newFixedThreadPool(3, runnable -> {
            Thread t = new Thread(runnable, "report-worker");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<String> overview = pool.submit(() -> overviewSection(items, students));
            Future<String> claimStats = pool.submit(() -> claimSection(claims));
            Future<String> hotspots = pool.submit(() -> hotspotSection(items));
            return "\n=========== LOSTLINK STATISTICS ===========\n"
                    + overview.get(10, TimeUnit.SECONDS)
                    + claimStats.get(10, TimeUnit.SECONDS)
                    + hotspots.get(10, TimeUnit.SECONDS)
                    + "===========================================";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Report was interrupted.";
        } catch (ExecutionException | TimeoutException e) {
            return "Report could not be created: " + e.getMessage();
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- sections (each runs as a Callable) ----------
    static String overviewSection(List<Item> items, int students) {
        StringBuilder sb = new StringBuilder("\n-- Overview --\n");
        sb.append("Registered students : ").append(students).append('\n');
        sb.append("Total reports       : ").append(items.size()).append('\n');
        sb.append("By type             : ").append(formatCounts(countBy(items, i -> i.getType().name()))).append('\n');
        sb.append("By status           : ").append(formatCounts(countBy(items, i -> i.getStatus().name()))).append('\n');
        sb.append(String.format("Recovery rate       : %.1f%% of found items returned%n", recoveryRate(items)));
        sb.append("Open for ").append(STALE_AFTER_DAYS).append("+ days   : ")
                .append(staleOpenItems(items, STALE_AFTER_DAYS, LocalDate.now()).size()).append('\n');
        return sb.toString();
    }

    static String claimSection(List<Claim> claims) {
        StringBuilder sb = new StringBuilder("\n-- Claims --\n");
        sb.append("Total claims        : ").append(claims.size()).append('\n');
        sb.append("By status           : ").append(formatCounts(countBy(claims, c -> c.getStatus().name()))).append('\n');
        claims.stream().map(Claim::getSubmittedAt).max(Comparator.naturalOrder())
                .ifPresent(t -> sb.append("Latest claim        : ").append(t).append('\n'));
        return sb.toString();
    }

    static String hotspotSection(List<Item> items) {
        StringBuilder sb = new StringBuilder("\n-- Top categories --\n");
        topCounts(items, i -> i.getCategory().toLowerCase(), 5).forEach(e -> sb.append(String.format("%-20s %d%n", e.getKey(), e.getValue())));
        sb.append("\n-- Top locations --\n");
        topCounts(items, i -> i.getLocation().toLowerCase(), 5).forEach(e -> sb.append(String.format("%-20s %d%n", e.getKey(), e.getValue())));
        if (items.isEmpty()) sb.append("(no reports yet)\n");
        return sb.toString();
    }

    // ---------- reusable calculations (also used by the tests) ----------
    public static <T> Map<String, Long> countBy(Collection<T> list, Function<T, String> key) {
        return list.stream().collect(Collectors.groupingBy(key, TreeMap::new, Collectors.counting()));
    }

    /** Share (in percent) of FOUND reports that were returned to their owner. */
    public static double recoveryRate(Collection<Item> items) {
        long found = items.stream().filter(i -> i.getType() == Item.Type.FOUND).count();
        if (found == 0) return 0.0;
        long returned = items.stream().filter(i -> i.getType() == Item.Type.FOUND && i.getStatus() == Item.Status.RETURNED).count();
        return 100.0 * returned / found;
    }

    /** OPEN reports whose date is at least the given number of days before "today". */
    public static List<Item> staleOpenItems(Collection<Item> items, int days, LocalDate today) {
        return items.stream()
                .filter(i -> i.getStatus() == Item.Status.OPEN)
                .filter(i -> ChronoUnit.DAYS.between(i.getDate(), today) >= days)
                .sorted()
                .collect(Collectors.toList());
    }

    public static <T> List<Map.Entry<String, Long>> topCounts(Collection<T> list, Function<T, String> key, int limit) {
        return countBy(list, key).entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(limit)
                .collect(Collectors.toList());
    }

    private static String formatCounts(Map<String, Long> counts) {
        if (counts.isEmpty()) return "-";
        return counts.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(", "));
    }
}
