package lostlink;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Saves the data file every minute in the background (ScheduledExecutorService), and retries a MySQL sync if an
 * earlier MySQL write failed. The normal save-after-every-change calls in the app are still in place.
 */
public final class AutoSaveService {
    private final DataStore store;
    private final ScheduledExecutorService scheduler;

    public AutoSaveService(DataStore store) {
        this.store = store;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "auto-save");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
    }

    public void start(long periodSeconds) {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                PersistenceManager.save(store);        // synchronizes on the store itself
                JdbcRepository.syncIfNeeded(store);
            } catch (Throwable t) {                    // an uncaught error would silently stop all future runs
                System.out.println("[auto-save] problem: " + t);
            }
        }, periodSeconds, periodSeconds, TimeUnit.SECONDS);
    }

    public void stop() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(3, TimeUnit.SECONDS)) scheduler.shutdownNow();
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
