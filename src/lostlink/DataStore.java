package lostlink;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.util.*;
import java.time.LocalDate;

/**
 * All LostLink data in memory. Every method that changes data is synchronized on the store
 * (the same monitor that PersistenceManager, MatchingService and AutoSaveService lock),
 * so the main thread and the background threads never see half-finished changes.
 */
public class DataStore implements Serializable {
    private static final long serialVersionUID = 1L;
    private static final int MAX_NOTICES = 2000;

    // Deliberately different collection implementations for different use cases.
    private final Map<String, User> users = new HashMap<>();                    // fast lookup by ID
    private final Map<String, Item> items = new LinkedHashMap<>();              // preserve report order
    private final Map<LocalDate, List<String>> itemsByDate = new TreeMap<>();   // date-wise index
    private final List<Item> itemHistory = new ArrayList<>();                   // indexed/list traversal
    private final Deque<String> pendingTaskIds = new LinkedList<>();       // queue-like task list
    private final Set<String> registeredEmails = new HashSet<>();               // uniqueness
    private final LinkedHashSet<String> recentSearches = new LinkedHashSet<>();// unique, insertion order
    private final TreeSet<Item> sortedItems = new TreeSet<>();                  // natural date ordering
    private final Map<String, Claim> claims = new LinkedHashMap<>();
    // Added later: personal inbox messages. Not final, because old save files do not contain it.
    private List<Notice> notices = new ArrayList<>();

    /** Old save files do not contain "notices"; give them an empty list so nothing is null. */
    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
        in.defaultReadObject();
        if (notices == null) notices = new ArrayList<>();
    }

    public Map<String,User> users(){return users;}
    public Map<String,Item> items(){return items;}
    public Map<String,Claim> claims(){return claims;}
    public List<Item> itemHistory(){return itemHistory;}
    public Deque<String> pendingTaskIds(){return pendingTaskIds;}
    public LinkedHashSet<String> recentSearches(){return recentSearches;}
    public TreeSet<Item> sortedItems(){return sortedItems;}

    // ---------- users ----------
    public synchronized void addUser(User u) {
        users.put(u.getId(),u);
        registeredEmails.add(u.getEmail().toLowerCase());
    }
    public synchronized boolean emailExists(String email){return registeredEmails.contains(email.toLowerCase());}
    public synchronized User findUserByEmail(String email) {
        for (User u : users.values()) if (u.getEmail().equalsIgnoreCase(email)) return u;
        return null;
    }
    public synchronized List<User> snapshotUsers() { return new ArrayList<>(users.values()); }
    public synchronized List<String> adminIds() {
        List<String> ids = new ArrayList<>();
        for (User u : users.values()) if (u.isAdmin()) ids.add(u.getId());
        return ids;
    }

    // ---------- items ----------
    public synchronized void addItem(Item item) {
        items.put(item.getId(),item);
        itemHistory.add(item);
        sortedItems.add(item);
        itemsByDate.computeIfAbsent(item.getDate(), d -> new ArrayList<>()).add(item.getId());
        pendingTaskIds.addLast(item.getId());
        notifyAll();   // wake the matching thread, which waits for new work
    }
    /** Edits a report and keeps the date index and the sorted set correct. Returns false if the item is gone. */
    public synchronized boolean updateItem(Item item, String name, String category,
                                           String description, String location, LocalDate date) {
        if (items.get(item.getId()) != item) return false;
        sortedItems.remove(item);                       // must be removed BEFORE its date changes
        removeFromDateIndex(item);
        item.update(name, category, description, location, date);
        sortedItems.add(item);
        itemsByDate.computeIfAbsent(date, d -> new ArrayList<>()).add(item.getId());
        pendingTaskIds.addLast(item.getId());           // let the matcher look at the new details
        notifyAll();
        return true;
    }
    /** Removes a report from every index, and also removes the claims that belong to it. */
    public synchronized boolean removeItem(String id) {
        Item item = items.remove(id);
        if (item == null) return false;
        itemHistory.removeIf(i -> i.getId().equals(id));
        sortedItems.remove(item);
        removeFromDateIndex(item);
        pendingTaskIds.remove(id);
        claims.values().removeIf(c -> c.getItemId().equals(id));
        return true;
    }
    private void removeFromDateIndex(Item item) {
        List<String> ids = itemsByDate.get(item.getDate());
        if (ids != null) {
            ids.remove(item.getId());
            if (ids.isEmpty()) itemsByDate.remove(item.getDate());
        }
    }
    public synchronized List<Item> snapshotItems() { return new ArrayList<>(items.values()); }
    public synchronized List<Item> itemsOn(LocalDate date) {
        List<Item> result = new ArrayList<>();
        for(String id : itemsByDate.getOrDefault(date, Collections.emptyList())) {
            Item item=items.get(id); if(item!=null) result.add(item);
        }
        return result;
    }

    // ---------- claims ----------
    public synchronized void addClaim(Claim c){claims.put(c.getId(),c);}
    public synchronized List<Claim> snapshotClaims() { return new ArrayList<>(claims.values()); }

    // ---------- searches ----------
    public synchronized void rememberSearch(String query) {
        recentSearches.remove(query);       // searching again moves it to the newest position
        recentSearches.add(query);
        while(recentSearches.size()>10) {
            Iterator<String> it=recentSearches.iterator();
            if(it.hasNext()){it.next();it.remove();}
        }
    }

    // ---------- notices (personal inbox) ----------
    public synchronized void addNotice(String userId, String message) {
        if (userId == null || !users.containsKey(userId)) return;
        notices.add(new Notice(userId, message));
        if (notices.size() > MAX_NOTICES) {            // keep the file small: drop the oldest already-read notices
            Iterator<Notice> it = notices.iterator();
            while (it.hasNext() && notices.size() > MAX_NOTICES) if (it.next().isRead()) it.remove();
        }
    }
    public synchronized List<Notice> noticesFor(String userId) {
        List<Notice> result = new ArrayList<>();
        for (Notice n : notices) if (n.getUserId().equals(userId)) result.add(n);
        return result;
    }
    public synchronized int unreadCount(String userId) {
        int count = 0;
        for (Notice n : notices) if (n.getUserId().equals(userId) && !n.isRead()) count++;
        return count;
    }
    public synchronized void markAllRead(String userId) {
        for (Notice n : notices) if (n.getUserId().equals(userId)) n.markRead();
    }

    // ---------- background work queue ----------
    /**
     * Guarded wait used by the matching thread: sleeps (without using CPU) until a new report is queued
     * or the timeout passes. Returns the next report ID, or null if nothing arrived in time.
     */
    public synchronized String takePendingTask(long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (pendingTaskIds.isEmpty()) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return null;
            wait(remaining);
        }
        return pendingTaskIds.pollFirst();
    }
}
