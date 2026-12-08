package lostlink;

import java.io.Serializable;
import java.util.*;
import java.time.LocalDate;

public class DataStore implements Serializable {
    private static final long serialVersionUID = 1L;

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

    public Map<String,User> users(){return users;}
    public Map<String,Item> items(){return items;}
    public Map<String,Claim> claims(){return claims;}
    public List<Item> itemHistory(){return itemHistory;}
    public Deque<String> pendingTaskIds(){return pendingTaskIds;}
    public LinkedHashSet<String> recentSearches(){return recentSearches;}
    public TreeSet<Item> sortedItems(){return sortedItems;}

    public void addUser(User u) {
        users.put(u.getId(),u);
        registeredEmails.add(u.getEmail().toLowerCase());
    }
    public boolean emailExists(String email){return registeredEmails.contains(email.toLowerCase());}
    public void addItem(Item item) {
        items.put(item.getId(),item);
        itemHistory.add(item);
        sortedItems.add(item);
        itemsByDate.computeIfAbsent(item.getDate(), d -> new ArrayList<>()).add(item.getId());
        pendingTaskIds.addLast(item.getId());
    }
    public void addClaim(Claim c){claims.put(c.getId(),c);}
    public List<Item> itemsOn(LocalDate date) {
        List<Item> result = new ArrayList<>();
        for(String id : itemsByDate.getOrDefault(date, Collections.emptyList())) {
            Item item=items.get(id); if(item!=null) result.add(item);
        }
        return result;
    }
    public void rememberSearch(String query) {
        recentSearches.add(query);
        while(recentSearches.size()>10) {
            Iterator<String> it=recentSearches.iterator();
            if(it.hasNext()){it.next();it.remove();}
        }
    }
}
