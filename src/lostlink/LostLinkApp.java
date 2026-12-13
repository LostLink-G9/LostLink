package lostlink;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class LostLinkApp {
    private static final Scanner sc = new Scanner(System.in);
    private static final AtomicInteger userSeq=new AtomicInteger(1), itemSeq=new AtomicInteger(1), claimSeq=new AtomicInteger(1);
    private static final int MAX_LOGIN_FAILURES = 3;
    private static final long LOCK_MILLIS = 30_000;
    private static final long AUTOSAVE_SECONDS = 60;
    private static DataStore store;
    private static NotificationCenter notifications;
    private static Thread notificationThread, matchingThread;
    private static MatchingService matchingService;
    private static AutoSaveService autoSave;
    private static User currentUser;
    /** email -> {failed attempts, locked-until time in ms}; protects accounts from password guessing. */
    private static final Map<String,long[]> loginFailures = new ConcurrentHashMap<>();

    /** Thrown when the keyboard input ends (Ctrl+D / Ctrl+Z or a finished script) so the app can close cleanly. */
    private static final class InputClosedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    public static void main(String[] args) {
        store=PersistenceManager.load();
        JdbcHistoryManager.initialize();
        initializeSequences();
        seedAdmin();
        startupSync();
        notifications=new NotificationCenter();
        matchingService=new MatchingService(store,notifications);
        notificationThread=new Thread(notifications,"notification-consumer");
        notificationThread.setDaemon(true);
        notificationThread.setPriority(Thread.NORM_PRIORITY);
        matchingThread=new Thread(matchingService,"matching-worker");
        matchingThread.setDaemon(true);
        matchingThread.setPriority(Thread.MIN_PRIORITY);
        notificationThread.start();
        matchingThread.start();
        autoSave=new AutoSaveService(store);
        autoSave.start(AUTOSAVE_SECONDS);

        System.out.println("======================================");
        System.out.println("       WELCOME TO LOSTLINK");
        System.out.println(" Campus Lost & Found Management System");
        System.out.println("======================================");
        boolean running=true;
        try {
            while(running) {
                System.out.println("\n1. Register  2. Login  3. Browse open reports  0. Exit");
                switch(readInt("Choose: ")) {
                    case 1 -> register();
                    case 2 -> login();
                    case 3 -> browseItems();
                    case 0 -> running=false;
                    default -> System.out.println("Invalid option.");
                }
            }
        } catch(InputClosedException e) {
            System.out.println("\nInput closed. Saving and exiting.");
        }
        shutdown();
        System.out.println("Thank you for using LostLink.");
    }

    private static void initializeSequences() {
        int maxUser=store.users().keySet().stream().filter(id->id.startsWith("U"))
                .mapToInt(LostLinkApp::numericSuffix).max().orElse(0);
        int maxItem=store.items().keySet().stream().filter(id->id.startsWith("I"))
                .mapToInt(LostLinkApp::numericSuffix).max().orElse(0);
        int maxClaim=store.claims().keySet().stream().filter(id->id.startsWith("C"))
                .mapToInt(LostLinkApp::numericSuffix).max().orElse(0);
        userSeq.set(maxUser+1); itemSeq.set(maxItem+1); claimSeq.set(maxClaim+1);
    }
    /** After records are imported or restored, make sure new IDs never collide with existing ones. */
    private static void refreshSequences() {
        synchronized(store) {
            for(String id:store.users().keySet()) if(id.startsWith("U")) { int next=numericSuffix(id)+1; userSeq.updateAndGet(c->Math.max(c,next)); }
            for(String id:store.items().keySet()) if(id.startsWith("I")) { int next=numericSuffix(id)+1; itemSeq.updateAndGet(c->Math.max(c,next)); }
            for(String id:store.claims().keySet()) if(id.startsWith("C")) { int next=numericSuffix(id)+1; claimSeq.updateAndGet(c->Math.max(c,next)); }
        }
    }
    private static int numericSuffix(String id) {
        try { return Integer.parseInt(id.substring(1)); }
        catch (NumberFormatException e) { return 0; }
    }
    private static String nextItemId() { return "I"+String.format("%04d",itemSeq.getAndIncrement()); }

    private static void seedAdmin() {
        boolean exists=store.users().values().stream().anyMatch(User::isAdmin);
        if(!exists) store.addUser(new User("ADMIN","Campus Admin","admin@lostlink.local","admin123",true));
        PersistenceManager.save(store);
    }

    /** At start-up, push everything in the data file to MySQL so both always agree. */
    private static void startupSync() {
        if(!JdbcHistoryManager.isAvailable()) return;
        JdbcRepository.SyncResult result=JdbcRepository.syncAll(store);
        if(result.ok()) System.out.println("MySQL synchronised: "+result.users()+" users, "+result.items()
                +" items, "+result.claims()+" claims.");
        else System.out.println("MySQL start-up sync failed; it will be retried automatically.");
    }

    private static void register() {
        System.out.println("\n--- Student Registration ---");
        String name, email, password;
        try {
            name=Validator.text("Name",readLine("Name: "),2,60);
            email=Validator.email(readLine("Email: "));
            if(store.emailExists(email)){System.out.println("This email is already registered.");return;}
            password=Validator.password(readLine("Password: "));
        } catch(IllegalArgumentException e) { System.out.println(e.getMessage()); return; }
        String id="U"+String.format("%03d",userSeq.getAndIncrement());
        User newUser = new User(id,name,email,password,false);
        synchronized(store){
            if(store.emailExists(email)){System.out.println("This email is already registered.");return;}
            store.addUser(newUser);
        }
        PersistenceManager.save(store);
        JdbcRepository.saveUser(newUser);
        JdbcHistoryManager.recordEvent("USER_REGISTERED", id,
                "Student registered: " + name + " (" + email + ")");
        System.out.println("Registration successful. Your user ID is "+id+".");
    }

    private static void login() {
        String email=readLine("Email (admin: admin@lostlink.local): ").toLowerCase();
        String password=readLine("Password: ");
        long secondsLeft=lockSecondsLeft(email);
        if(secondsLeft>0){System.out.println("Too many failed attempts. Try again in "+secondsLeft+" seconds.");return;}
        User user=store.findUserByEmail(email);
        if(user==null || !user.checkPassword(password)) {
            recordLoginFailure(email);
            System.out.println("Invalid email or password.");
            return;
        }
        loginFailures.remove(email);
        if(user.usesLegacyPassword()) {   // account from an older version: upgrade its password to a salted hash
            user.setPassword(password);
            PersistenceManager.save(store);
            JdbcRepository.saveUser(user);
        }
        currentUser=user;
        System.out.println("Welcome, "+currentUser.getName()+"!");
        int unread=store.unreadCount(currentUser.getId());
        if(unread>0) System.out.println("You have "+unread+" unread notification(s)"
                +(currentUser.isAdmin()?". Choose option 11 in the Admin menu to read them." : ". Choose option 7 in the Student menu to read them."));
        try {
            if(currentUser.isAdmin()) adminMenu(); else studentMenu();
        } finally {
            currentUser=null;
        }
    }
    private static long lockSecondsLeft(String email) {
        long[] state=loginFailures.get(email);
        if(state==null) return 0;
        long left=state[1]-System.currentTimeMillis();
        return left>0 ? (left+999)/1000 : 0;
    }
    private static void recordLoginFailure(String email) {
        if(loginFailures.size()>1000) loginFailures.clear();
        long[] state=loginFailures.computeIfAbsent(email,k->new long[2]);
        synchronized(state) {
            state[0]++;
            if(state[0]>=MAX_LOGIN_FAILURES) {
                state[0]=0;
                state[1]=System.currentTimeMillis()+LOCK_MILLIS;
                System.out.println("Too many failed attempts. Login for this email is locked for "+(LOCK_MILLIS/1000)+" seconds.");
            }
        }
    }

    private static void studentMenu() {
        boolean back=false;
        while(!back) {
            System.out.println("\n--- Student Menu ---");
            System.out.println("1. Report lost item  2. Report found item  3. Browse/search reports");
            System.out.println("4. Submit claim  5. My reports and claims  6. Recent searches");
            System.out.println("7. My notifications ("+store.unreadCount(currentUser.getId())+" new)  8. Edit/delete my report");
            System.out.println("9. Find possible matches for my report  10. Change password  0. Logout");
            switch(readInt("Choose: ")) {
                case 1 -> reportItem(Item.Type.LOST);
                case 2 -> reportItem(Item.Type.FOUND);
                case 3 -> browseItems();
                case 4 -> submitClaim();
                case 5 -> myRecords();
                case 6 -> {System.out.println("Recent searches: "+store.recentSearches());}
                case 7 -> showNotifications();
                case 8 -> manageMyReports();
                case 9 -> findMatches();
                case 10 -> changePassword();
                case 0 -> back=true;
                default -> System.out.println("Invalid option.");
            }
        }
    }

    private static void reportItem(Item.Type type) {
        System.out.println("\n--- Report "+type+" Item ---");
        String name=readText("Item name: ","Item name",2,100);
        String category=readText("Category: ","Category",2,50);
        String description=readOptionalText("Description / identifying details: ","Description",500);
        String location=readText("Last seen / found location: ","Location",2,100);
        LocalDate date=readReportDate("Date (YYYY-MM-DD): ");
        String id=nextItemId();
        Item item=new Item(id,currentUser.getId(),name,category,description,location,date,type);
        synchronized(store){store.addItem(item);}
        PersistenceManager.save(store);
        JdbcRepository.saveItem(item);
        JdbcHistoryManager.recordEvent("ITEM_REPORTED", id,
                type + " item reported: " + name + " | category=" + category
                        + " | location=" + location + " | date=" + date);
        System.out.println("Report submitted. Item ID: "+id);
        System.out.println("A background matching thread will check for possible matches.");
    }

    private static void browseItems() {
        String query=readLine("Search keyword (press Enter for all): ").trim().toLowerCase();
        if(query.length()>50) query=query.substring(0,50);
        if(!query.isEmpty()) store.rememberSearch(query);
        List<Item> results=new ArrayList<>();
        Iterator<Item> iterator=store.snapshotItems().iterator();
        while(iterator.hasNext()) {
            Item item=iterator.next();
            if(item.getStatus()==Item.Status.OPEN &&
                    (query.isEmpty() || item.getName().toLowerCase().contains(query)
                    || item.getCategory().toLowerCase().contains(query)
                    || item.getLocation().toLowerCase().contains(query))) results.add(item);
        }
        // Comparator: newest reports first, then item name.
        results.sort(Comparator.comparing(Item::getDate).reversed().thenComparing(Item::getName,String.CASE_INSENSITIVE_ORDER));
        if(results.isEmpty()) System.out.println("No matching open reports found.");
        else results.forEach(System.out::println);
        // ListIterator demonstrates bidirectional traversal.
        ListIterator<Item> li=results.listIterator();
        while(li.hasNext()) li.next();
    }

    private static void submitClaim() {
        String itemId=readLine("Item ID to claim: ").toUpperCase();
        Item item;
        synchronized(store){ item=store.items().get(itemId); }
        if(item==null || item.getStatus()!=Item.Status.OPEN || item.getType()!=Item.Type.FOUND) {
            System.out.println("That found report is unavailable.");return;
        }
        if(item.getOwnerId().equals(currentUser.getId())) {
            System.out.println("You cannot claim your own found report.");return;
        }
        String proofInput=readLine("Private identifying detail only the owner would know: ");
        if(proofInput.isBlank()){System.out.println("Claim proof cannot be empty.");return;}
        String proof;
        try { proof=Validator.text("Claim proof",proofInput,1,500); }
        catch(IllegalArgumentException e) { System.out.println(e.getMessage()); return; }
        String id="C"+String.format("%04d",claimSeq.getAndIncrement());
        Claim claim=new Claim(id,itemId,currentUser.getId(),proof);
        boolean created;
        synchronized(store) {   // check again and change in one step, so two claims can never win the same item
            created=item.getStatus()==Item.Status.OPEN;
            if(created) { store.addClaim(claim); item.setStatus(Item.Status.CLAIMED); }
        }
        if(!created) { System.out.println("That found report is unavailable."); return; }
        PersistenceManager.save(store);
        JdbcRepository.saveItemsAndClaim(List.of(item),claim);
        JdbcHistoryManager.recordEvent("CLAIM_SUBMITTED", id,
                "Claim submitted for item " + itemId + " by user " + currentUser.getId());
        notifications.publish("New claim "+id+" submitted for item "+itemId+". Admin review required.");
        for(String adminId:store.adminIds())
            store.addNotice(adminId,"New claim "+id+" for item "+itemId+" ("+item.getName()+") needs review.");
        store.addNotice(item.getOwnerId(),"Someone submitted a claim for the item you found ("+itemId+", "+item.getName()+"). An admin will review it.");
        System.out.println("Claim submitted with ID "+id+". An admin will review it.");
    }

    private static void myRecords() {
        System.out.println("\nMy item reports:");
        store.snapshotItems().stream().filter(i->i.getOwnerId().equals(currentUser.getId())).forEach(System.out::println);
        System.out.println("My claims:");
        store.snapshotClaims().stream().filter(c->c.getClaimantId().equals(currentUser.getId())).forEach(System.out::println);
    }

    // ------------------------------------------------------------------ new student features
    private static void showNotifications() {
        List<Notice> list=store.noticesFor(currentUser.getId());
        if(list.isEmpty()) { System.out.println("You have no notifications."); return; }
        System.out.println("\n--- My notifications (newest first, * = new) ---");
        for(int i=list.size()-1, shown=0; i>=0 && shown<30; i--, shown++) System.out.println(list.get(i));
        store.markAllRead(currentUser.getId());
        PersistenceManager.save(store);
    }

    private static void manageMyReports() {
        System.out.println("\n--- Edit / delete my report ---");
        List<Item> mine=store.snapshotItems().stream()
                .filter(i->i.getOwnerId().equals(currentUser.getId())).toList();
        if(mine.isEmpty()) { System.out.println("You have not reported anything yet."); return; }
        mine.forEach(System.out::println);
        String id=readLine("Report ID (Enter to cancel): ").toUpperCase();
        if(id.isEmpty()) return;
        Item item;
        synchronized(store){ item=store.items().get(id); }
        if(item==null || !item.getOwnerId().equals(currentUser.getId())) { System.out.println("You can only change your own reports."); return; }
        if(item.getStatus()!=Item.Status.OPEN) { System.out.println("Only OPEN reports can be changed (this one is "+item.getStatus()+")."); return; }
        switch(readInt("1. Edit details  2. Delete report  0. Cancel: ")) {
            case 1 -> {
                String name=readTextOrKeep("New name",item.getName(),2,100);
                String category=readTextOrKeep("New category",item.getCategory(),2,50);
                String description=readTextOrKeep("New description",item.getDescription(),0,500);
                String location=readTextOrKeep("New location",item.getLocation(),2,100);
                LocalDate date=readDateOrKeep(item.getDate());
                boolean updated;
                synchronized(store){
                    updated=item.getStatus()==Item.Status.OPEN
                            && store.updateItem(item,name,category,description,location,date);
                }
                if(!updated) { System.out.println("The report changed meanwhile and could not be edited."); return; }
                PersistenceManager.save(store);
                JdbcRepository.saveItem(item);
                JdbcHistoryManager.recordEvent("ITEM_UPDATED",id,"Report edited: "+name+" | category="+category
                        +" | location="+location+" | date="+date);
                System.out.println("Report updated.");
            }
            case 2 -> {
                boolean hasClaims=store.snapshotClaims().stream().anyMatch(c->c.getItemId().equals(id));
                if(hasClaims) { System.out.println("This report has claim history and cannot be deleted. Ask an admin."); return; }
                if(!readLine("Type YES to delete "+id+": ").equalsIgnoreCase("yes")) { System.out.println("Nothing deleted."); return; }
                boolean removed;
                synchronized(store){ removed=item.getStatus()==Item.Status.OPEN && store.removeItem(id); }
                if(!removed) { System.out.println("The report could not be deleted."); return; }
                PersistenceManager.save(store);
                JdbcRepository.deleteItem(id);
                JdbcHistoryManager.recordEvent("ITEM_DELETED",id,"Report deleted by its owner "+currentUser.getId());
                System.out.println("Report deleted.");
            }
            case 0 -> System.out.println("Cancelled.");
            default -> System.out.println("Invalid option.");
        }
    }

    private static void findMatches() {
        String id=readLine("Your report ID: ").toUpperCase();
        Item item;
        synchronized(store){ item=store.items().get(id); }
        if(item==null || !item.getOwnerId().equals(currentUser.getId())) { System.out.println("Choose one of your own reports."); return; }
        if(item.getStatus()!=Item.Status.OPEN) { System.out.println("Matching is only done for OPEN reports."); return; }
        List<MatchingService.ScoredMatch> ranked=MatchingService.rankMatches(item,store.snapshotItems());
        if(ranked.isEmpty()) { System.out.println("No possible matches yet. You will get a notification if one appears."); return; }
        System.out.println("Possible matches for "+item.getId()+" ("+item.getName()+"), best first:");
        ranked.stream().limit(5).forEach(m->System.out.println("score "+m.score()+" | "+m.item()));
        if(item.getType()==Item.Type.LOST) System.out.println("To claim a found item use 'Submit claim' with its ID.");
    }

    private static void changePassword() {
        if(!currentUser.checkPassword(readLine("Current password: "))) { System.out.println("Current password is incorrect."); return; }
        String newPassword;
        try { newPassword=Validator.password(readLine("New password: ")); }
        catch(IllegalArgumentException e) { System.out.println(e.getMessage()); return; }
        if(!readLine("Confirm new password: ").equals(newPassword)) { System.out.println("Passwords do not match."); return; }
        synchronized(store){ currentUser.setPassword(newPassword); }
        PersistenceManager.save(store);
        JdbcRepository.saveUser(currentUser);
        JdbcHistoryManager.recordEvent("PASSWORD_CHANGED",currentUser.getId(),"Password changed by the user");
        System.out.println("Password changed.");
    }

    // ------------------------------------------------------------------ admin
    private static void adminMenu() {
        boolean back=false;
        while(!back) {

                    System.out.println("\n--- Admin Menu ---");
                    System.out.println("1. View all items  2. View pending claims  3. Review claim");
                    System.out.println("4. View date-wise reports  5. Sort items by date");
                    System.out.println("6. View MySQL activity history");
                    System.out.println("7. CSV Import / Export");
                    System.out.println("8. Statistics report  9. MySQL database tools");
                    System.out.println("10. Manage users / items / claims  11. My notifications ("+store.unreadCount(currentUser.getId())+" new)");
                    System.out.println("0. Logout");

            switch(readInt("Choose: ")) {
                case 1 -> store.snapshotItems().forEach(System.out::println);
                case 2 -> store.snapshotClaims().stream().filter(c->c.getStatus()==Claim.Status.PENDING).forEach(System.out::println);
                case 3 -> reviewClaim();
                case 4 -> dateWiseReports();
                case 5 -> {
                    // TreeSet uses Item.compareTo; PriorityQueue demonstrates priority ordering.
                    PriorityQueue<Item> priority;
                    synchronized(store){ priority=new PriorityQueue<>(store.sortedItems()); }
                    while(!priority.isEmpty()) System.out.println(priority.poll());
                }
                case 6 -> JdbcHistoryManager.showHistory();
                case 7 -> csvMenu();
                case 8 -> System.out.println(ReportService.generate(store));
                case 9 -> databaseMenu();
                case 10 -> manageMenu();
                case 11 -> showNotifications();
                case 0 -> back=true;
                default -> System.out.println("Invalid option.");
            }
        }
    }

private static void csvMenu() {

    boolean back = false;

    while (!back) {

        System.out.println("\n--- CSV IMPORT / EXPORT ---");
        System.out.println("1. Export all items");
        System.out.println("2. Export all claims");
        System.out.println("3. Import items from CSV");
        System.out.println("4. Import claims from CSV");
        System.out.println("0. Back");

        switch (readInt("Choose: ")) {

            case 1 -> {
                Path file = readPath("Save items to", CsvManager.ITEMS_FILE);
                if (file != null) {
                    int rows = CsvManager.exportItems(store, file);
                    if (rows >= 0) JdbcHistoryManager.recordEvent("CSV_EXPORT", "items", rows + " items exported to " + file);
                }
            }

            case 2 -> {
                Path file = readPath("Save claims to", CsvManager.CLAIMS_FILE);
                if (file != null) {
                    int rows = CsvManager.exportClaims(store, file);
                    if (rows >= 0) JdbcHistoryManager.recordEvent("CSV_EXPORT", "claims", rows + " claims exported to " + file);
                }
            }

            case 3 -> {
                Path file = readPath("Import items from", CsvManager.ITEMS_FILE);
                if (file != null) {
                    CsvManager.ImportResult result = CsvManager.importItems(store, file, LostLinkApp::nextItemId);
                    afterImport("items", file, result);
                }
            }

            case 4 -> {
                Path file = readPath("Import claims from", CsvManager.CLAIMS_FILE);
                if (file != null) {
                    CsvManager.ImportResult result = CsvManager.importClaims(store, file);
                    afterImport("claims", file, result);
                }
            }

            case 0 -> back = true;

            default -> System.out.println("Invalid option.");
        }
    }
}

    /** Common steps after a CSV import: keep IDs unique, save the data file, update MySQL and write history. */
    private static void afterImport(String label, Path file, CsvManager.ImportResult result) {
        if (result.imported == 0) return;
        refreshSequences();   // keep the next generated IDs unique
        PersistenceManager.save(store);
        JdbcRepository.syncAll(store);
        JdbcHistoryManager.recordEvent("CSV_IMPORT", label, result.imported + " " + label + " imported from " + file
                + " (duplicates=" + result.duplicates + ", invalid=" + result.invalid + ")");
    }

    private static void reviewClaim() {
        String id=readLine("Claim ID: ").toUpperCase();
        Claim claim=store.claims().get(id);
        if(claim==null || claim.getStatus()!=Claim.Status.PENDING){System.out.println("Pending claim not found.");return;}
        System.out.println(claim);
        System.out.println("Private proof: "+claim.getProof());
        int choice=readInt("1. Approve  2. Reject: ");
        List<Item> changedItems=new ArrayList<>();
        Item item;
        synchronized(store) {
            item=store.items().get(claim.getItemId());
            if(claim.getStatus()!=Claim.Status.PENDING){System.out.println("Pending claim not found.");return;}
            if(choice==1) {
                claim.setStatus(Claim.Status.APPROVED);
                if(item!=null) {
                    // Match while both reports are still OPEN because matches()
                    // deliberately ignores reports that have already been resolved.
                    Iterator<Item> iterator=store.items().values().iterator();
                    while(iterator.hasNext()) {
                        Item lostItem=iterator.next();
                        if(lostItem.getType()==Item.Type.LOST
                                && lostItem.getStatus()==Item.Status.OPEN
                                && lostItem.getOwnerId().equals(claim.getClaimantId())
                                && item.matches(lostItem)) {
                            lostItem.setStatus(Item.Status.RETURNED);
                            changedItems.add(lostItem);
                            break;
                        }
                    }
                    item.setStatus(Item.Status.RETURNED);
                    changedItems.add(item);
                }
                notifications.publish("Claim "+id+" approved. Item marked as returned.");
            } else if(choice==2) {
                claim.setStatus(Claim.Status.REJECTED);
                if(item!=null){item.setStatus(Item.Status.OPEN); changedItems.add(item);}
                notifications.publish("Claim "+id+" rejected.");
            } else {System.out.println("No change made.");return;}
        }
        PersistenceManager.save(store);
        JdbcRepository.saveItemsAndClaim(changedItems,claim);
        String eventType = claim.getStatus() == Claim.Status.APPROVED
                ? "CLAIM_APPROVED" : "CLAIM_REJECTED";
        JdbcHistoryManager.recordEvent(eventType, id,
                "Admin reviewed claim for item " + claim.getItemId()
                        + "; resulting item status=" + (item==null ? "item no longer exists" : item.getStatus()));
        // Personal messages for the people involved.
        if(claim.getStatus()==Claim.Status.APPROVED) {
            store.addNotice(claim.getClaimantId(),"Your claim "+id+" for item "+claim.getItemId()+" was APPROVED. Please collect it from the campus admin.");
            if(item!=null) store.addNotice(item.getOwnerId(),"The item you found ("+item.getId()+", "+item.getName()+") was returned to its owner. Thank you!");
        } else {
            store.addNotice(claim.getClaimantId(),"Your claim "+id+" for item "+claim.getItemId()+" was REJECTED.");
        }
        PersistenceManager.save(store);
        System.out.println("Claim review completed.");
    }

    private static void dateWiseReports() {
        LocalDate date=readDate("Enter date (YYYY-MM-DD): ");
        List<Item> list=store.itemsOn(date);
        if(list.isEmpty())System.out.println("No reports on this date.");
        else list.forEach(System.out::println);
    }

    // ------------------------------------------------------------------ admin: MySQL database tools
    private static void databaseMenu() {
        boolean back=false;
        while(!back) {
            System.out.println("\n--- MYSQL DATABASE TOOLS ---");
            System.out.println("MySQL status: "+(JdbcHistoryManager.isAvailable()?"connected":"NOT connected")
                    +(JdbcHistoryManager.needsSync()?" (changes waiting to be synchronised)":""));
            System.out.println("1. Database information  2. Sync all data to MySQL  3. Restore missing records from MySQL");
            System.out.println("4. Search items in MySQL  5. Compare local data with MySQL  6. Filter activity history");
            System.out.println("7. Delete old history rows  8. Reconnect to MySQL  9. Delete an item record from MySQL only");
            System.out.println("0. Back");
            switch(readInt("Choose: ")) {
                case 1 -> JdbcRepository.printDatabaseInfo();
                case 2 -> {
                    if(!JdbcHistoryManager.requireAvailable()) break;
                    JdbcRepository.SyncResult r=JdbcRepository.syncAll(store);
                    if(r.ok()) {
                        System.out.println("Synchronised "+r.users()+" users, "+r.items()+" items, "+r.claims()+" claims.");
                        JdbcHistoryManager.recordEvent("DB_SYNC","all","Full sync: "+r.users()+" users, "+r.items()+" items, "+r.claims()+" claims");
                    } else System.out.println("Sync failed; nothing was changed in MySQL (transaction rolled back).");
                }
                case 3 -> {
                    JdbcRepository.RestoreResult r=JdbcRepository.restoreMissing(store);
                    if(r.ok()) {
                        refreshSequences();
                        PersistenceManager.save(store);
                        System.out.println("Restored "+r.users()+" users, "+r.items()+" items, "+r.claims()+" claims"
                                +(r.skipped()>0?" ("+r.skipped()+" rows skipped because they were damaged or incomplete)":"")+".");
                        JdbcHistoryManager.recordEvent("DB_RESTORE","all","Restored "+r.users()+" users, "+r.items()+" items, "+r.claims()+" claims from MySQL");
                    }
                }
                case 4 -> searchMysql();
                case 5 -> compareWithMysql();
                case 6 -> {
                    String type=readLine("Event type (e.g. ITEM_REPORTED, CLAIM_APPROVED; Enter for all): ");
                    int limit=readInt("How many rows (1-1000): ");
                    JdbcHistoryManager.showHistory(type,Math.min(1000,Math.max(1,limit)));
                }
                case 7 -> {
                    int days=readInt("Delete history older than how many days? ");
                    if(days<1) { System.out.println("Days must be at least 1."); break; }
                    if(!readLine("Type YES to confirm: ").equalsIgnoreCase("yes")) { System.out.println("Nothing deleted."); break; }
                    int rows=JdbcHistoryManager.purgeHistoryOlderThan(days);
                    if(rows>=0) {
                        System.out.println("Deleted "+rows+" history row(s).");
                        JdbcHistoryManager.recordEvent("HISTORY_PURGED","history","Deleted "+rows+" rows older than "+days+" days");
                    }
                }
                case 8 -> {
                    if(JdbcHistoryManager.initialize()) {
                        if(JdbcHistoryManager.needsSync()) {
                            JdbcRepository.SyncResult r=JdbcRepository.syncAll(store);
                            System.out.println(r.ok()?"Pending changes were synchronised.":"Reconnected, but the sync failed.");
                        }
                    }
                }
                case 9 -> {
                    if(!JdbcHistoryManager.requireAvailable()) break;
                    String itemId=readLine("Item ID to delete from MySQL only: ").toUpperCase();
                    if(!readLine("Type YES to delete "+itemId+" (and its claims) from MySQL: ").equalsIgnoreCase("yes")) { System.out.println("Nothing deleted."); break; }
                    int rows=JdbcRepository.deleteItem(itemId);
                    if(rows>=0) System.out.println("MySQL rows deleted: "+rows
                            +(rows>0?" (the local copy is untouched; 'Sync all' would put it back)":""));
                }
                case 0 -> back=true;
                default -> System.out.println("Invalid option.");
            }
        }
    }

    private static void searchMysql() {
        if(!JdbcHistoryManager.requireAvailable()) return;
        String keyword=readLine("Keyword in name/category/location (Enter for any): ");
        String status=readLine("Status OPEN / CLAIMED / RETURNED (Enter for any): ").toUpperCase();
        String type=readLine("Type LOST / FOUND (Enter for any): ").toUpperCase();
        if(!status.isEmpty() && Arrays.stream(Item.Status.values()).noneMatch(s->s.name().equals(status))) { System.out.println("Unknown status."); return; }
        if(!type.isEmpty() && Arrays.stream(Item.Type.values()).noneMatch(t->t.name().equals(type))) { System.out.println("Unknown type."); return; }
        List<Item> found=JdbcRepository.search(keyword,status,type);
        if(found.isEmpty()) System.out.println("No items found in MySQL.");
        else { System.out.println(found.size()+" item(s) found in MySQL:"); found.forEach(System.out::println); }
    }

    private static void compareWithMysql() {
        long[] remote=JdbcRepository.countRows();
        if(remote==null) { JdbcHistoryManager.requireAvailable(); return; }
        long users=store.snapshotUsers().size(), items=store.snapshotItems().size(), claims=store.snapshotClaims().size();
        System.out.println("\n            local   MySQL");
        System.out.printf("users   %9d %7d  %s%n",users,remote[0],users==remote[0]?"OK":"DIFFERENT");
        System.out.printf("items   %9d %7d  %s%n",items,remote[1],items==remote[1]?"OK":"DIFFERENT");
        System.out.printf("claims  %9d %7d  %s%n",claims,remote[2],claims==remote[2]?"OK":"DIFFERENT");
        Map<String,Long> localByStatus=ReportService.countBy(store.snapshotItems(),i->i.getStatus().name());
        System.out.println("Items by status (local):  "+localByStatus);
        System.out.println("Items by status (MySQL):  "+new TreeMap<>(JdbcRepository.countItemsByStatus()));
        if(users!=remote[0]||items!=remote[1]||claims!=remote[2])
            System.out.println("Counts differ: use 'Sync all data to MySQL' (local -> MySQL) or 'Restore missing records' (MySQL -> local).");
    }

    // ------------------------------------------------------------------ admin: manage
    private static void manageMenu() {
        boolean back=false;
        while(!back) {
            System.out.println("\n--- MANAGE USERS / ITEMS / CLAIMS ---");
            System.out.println("1. List users  2. View all claims  3. Change an item's status  4. Delete a report  0. Back");
            switch(readInt("Choose: ")) {
                case 1 -> store.snapshotUsers().stream().sorted(Comparator.comparing(User::getId)).forEach(System.out::println);
                case 2 -> store.snapshotClaims().forEach(System.out::println);
                case 3 -> adminChangeStatus();
                case 4 -> adminDeleteItem();
                case 0 -> back=true;
                default -> System.out.println("Invalid option.");
            }
        }
    }

    private static void adminChangeStatus() {
        String id=readLine("Item ID: ").toUpperCase();
        Item item;
        synchronized(store){ item=store.items().get(id); }
        if(item==null) { System.out.println("Item not found."); return; }
        System.out.println(item);
        Item.Status status=switch(readInt("New status  1. OPEN  2. CLAIMED  3. RETURNED  0. Cancel: ")) {
            case 1 -> Item.Status.OPEN;
            case 2 -> Item.Status.CLAIMED;
            case 3 -> Item.Status.RETURNED;
            default -> null;
        };
        if(status==null) { System.out.println("No change made."); return; }
        Item.Status old=item.getStatus();
        synchronized(store){ item.setStatus(status); }
        PersistenceManager.save(store);
        int rows=JdbcRepository.updateItemStatus(id,status);   // UPDATE ... WHERE item_id = ?
        if(rows==0) JdbcRepository.saveItem(item);             // the row was never stored in MySQL: insert it
        else if(rows>0) System.out.println("MySQL rows updated: "+rows);
        JdbcHistoryManager.recordEvent("ITEM_STATUS_CHANGED",id,"Admin changed status "+old+" -> "+status);
        System.out.println("Status changed to "+status+".");
    }

    private static void adminDeleteItem() {
        String id=readLine("Item ID to delete: ").toUpperCase();
        Item item;
        synchronized(store){ item=store.items().get(id); }
        if(item==null) { System.out.println("Item not found."); return; }
        System.out.println(item);
        if(!readLine("Type YES to delete this report and its claims: ").equalsIgnoreCase("yes")) { System.out.println("Nothing deleted."); return; }
        boolean removed;
        synchronized(store){ removed=store.removeItem(id); }
        if(!removed) { System.out.println("Item not found."); return; }
        PersistenceManager.save(store);
        JdbcRepository.deleteItem(id);
        JdbcHistoryManager.recordEvent("ITEM_DELETED",id,"Report deleted by admin "+currentUser.getId());
        System.out.println("Report deleted.");
    }

    // ------------------------------------------------------------------ input helpers
    private static int readInt(String prompt) {
        while(true) {
            try{return Integer.parseInt(readLine(prompt));}
            catch(NumberFormatException e){System.out.println("Please enter a number.");}
        }
    }
    private static String readLine(String prompt) {
        System.out.print(prompt);
        try { return sc.nextLine().trim(); }
        catch(NoSuchElementException | IllegalStateException e) { throw new InputClosedException(); }
    }
    private static LocalDate readDate(String prompt) {
        while(true) {
            try{return LocalDate.parse(readLine(prompt));}
            catch(DateTimeParseException e){System.out.println("Use the format YYYY-MM-DD.");}
        }
    }
    /** Like readDate, but the date may not be in the future. */
    private static LocalDate readReportDate(String prompt) {
        while(true) {
            try{return Validator.reportDate(readDate(prompt));}
            catch(IllegalArgumentException e){System.out.println(e.getMessage());}
        }
    }
    private static String readText(String prompt, String field, int min, int max) {
        while(true) {
            try{return Validator.text(field,readLine(prompt),min,max);}
            catch(IllegalArgumentException e){System.out.println(e.getMessage());}
        }
    }
    private static String readOptionalText(String prompt, String field, int max) { return readText(prompt,field,0,max); }
    /** Edit helper: pressing Enter keeps the current value. */
    private static String readTextOrKeep(String label, String current, int min, int max) {
        while(true) {
            String input=readLine(label+" ["+current+"] (Enter to keep): ");
            if(input.isEmpty()) return current;
            try{return Validator.text(label,input,min,max);}
            catch(IllegalArgumentException e){System.out.println(e.getMessage());}
        }
    }
    private static LocalDate readDateOrKeep(LocalDate current) {
        while(true) {
            String input=readLine("New date ["+current+"] (Enter to keep): ");
            if(input.isEmpty()) return current;
            try{return Validator.reportDate(LocalDate.parse(input));}
            catch(DateTimeParseException e){System.out.println("Use the format YYYY-MM-DD.");}
            catch(IllegalArgumentException e){System.out.println(e.getMessage());}
        }
    }
    private static Path readPath(String label, String defaultName) {
        String input=readLine(label+" [Enter = "+defaultName+"]: ");
        if(input.isEmpty()) input=defaultName;
        if(input.length()>1 && input.startsWith("\"") && input.endsWith("\"")) input=input.substring(1,input.length()-1);
        try { return Paths.get(input); }
        catch(InvalidPathException e) { System.out.println("That is not a valid file path."); return null; }
    }

    private static void shutdown() {
        autoSave.stop();
        matchingService.shutdown();
        notifications.shutdown();
        matchingThread.interrupt();
        notificationThread.interrupt();
        try {matchingThread.join(1000); notificationThread.join(1000);}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
        PersistenceManager.save(store);
        JdbcRepository.syncIfNeeded(store);
    }
}
