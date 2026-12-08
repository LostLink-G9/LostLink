package lostlink;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

public class LostLinkApp {
    private static final Scanner sc = new Scanner(System.in);
    private static final AtomicInteger userSeq=new AtomicInteger(1), itemSeq=new AtomicInteger(1), claimSeq=new AtomicInteger(1);
    private static DataStore store;
    private static NotificationCenter notifications;
    private static Thread notificationThread, matchingThread;
    private static MatchingService matchingService;
    private static User currentUser;

    public static void main(String[] args) {
        store=PersistenceManager.load();
        JdbcHistoryManager.initialize();
        initializeSequences();
        seedAdmin();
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

        System.out.println("======================================");
        System.out.println("       WELCOME TO LOSTLINK");
        System.out.println(" Campus Lost & Found Management System");
        System.out.println("======================================");
        boolean running=true;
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
    private static int numericSuffix(String id) {
        try { return Integer.parseInt(id.substring(1)); }
        catch (NumberFormatException e) { return 0; }
    }

    private static void seedAdmin() {
        boolean exists=store.users().values().stream().anyMatch(User::isAdmin);
        if(!exists) store.addUser(new User("ADMIN","Campus Admin","admin@lostlink.local","admin123",true));
        PersistenceManager.save(store);
    }

    private static void register() {
        System.out.println("\n--- Student Registration ---");
        String name=readLine("Name: "), email=readLine("Email: ").toLowerCase();
        if(!email.matches("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+$")) {System.out.println("Enter a valid email.");return;}
        if(store.emailExists(email)){System.out.println("This email is already registered.");return;}
        String password=readLine("Password: ");
        if(password.length()<4){System.out.println("Password must contain at least 4 characters.");return;}
        String id="U"+String.format("%03d",userSeq.getAndIncrement());
        User newUser = new User(id,name,email,password,false);
        synchronized(store){store.addUser(newUser);}
        PersistenceManager.save(store);
        JdbcHistoryManager.recordEvent("USER_REGISTERED", id,
                "Student registered: " + name + " (" + email + ")");
        System.out.println("Registration successful. Your user ID is "+id+".");
    }

    private static void login() {
        String email=readLine("Email (admin: admin@lostlink.local): ").toLowerCase();
        String password=readLine("Password: ");
        currentUser=store.users().values().stream()
                .filter(u->u.getEmail().equalsIgnoreCase(email)&&u.getPassword().equals(password))
                .findFirst().orElse(null);
        if(currentUser==null){System.out.println("Invalid email or password.");return;}
        System.out.println("Welcome, "+currentUser.getName()+"!");
        if(currentUser.isAdmin()) adminMenu(); else studentMenu();
        currentUser=null;
    }

    private static void studentMenu() {
        boolean back=false;
        while(!back) {
            System.out.println("\n--- Student Menu ---");
            System.out.println("1. Report lost item  2. Report found item  3. Browse/search reports");
            System.out.println("4. Submit claim  5. My reports and claims  6. Recent searches  0. Logout");
            switch(readInt("Choose: ")) {
                case 1 -> reportItem(Item.Type.LOST);
                case 2 -> reportItem(Item.Type.FOUND);
                case 3 -> browseItems();
                case 4 -> submitClaim();
                case 5 -> myRecords();
                case 6 -> {System.out.println("Recent searches: "+store.recentSearches());}
                case 0 -> back=true;
                default -> System.out.println("Invalid option.");
            }
        }
    }

    private static void reportItem(Item.Type type) {
        System.out.println("\n--- Report "+type+" Item ---");
        String name=readLine("Item name: "), category=readLine("Category: ");
        String description=readLine("Description / identifying details: ");
        String location=readLine("Last seen / found location: ");
        LocalDate date=readDate("Date (YYYY-MM-DD): ");
        String id="I"+String.format("%04d",itemSeq.getAndIncrement());
        Item item=new Item(id,currentUser.getId(),name,category,description,location,date,type);
        synchronized(store){store.addItem(item);}
        PersistenceManager.save(store);
        JdbcHistoryManager.recordEvent("ITEM_REPORTED", id,
                type + " item reported: " + name + " | category=" + category
                        + " | location=" + location + " | date=" + date);
        System.out.println("Report submitted. Item ID: "+id);
        System.out.println("A background matching thread will check for possible matches.");
    }

    private static void browseItems() {
        String query=readLine("Search keyword (press Enter for all): ").trim().toLowerCase();
        if(!query.isEmpty()) store.rememberSearch(query);
        List<Item> results=new ArrayList<>();
        Iterator<Item> iterator=store.items().values().iterator();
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
        Item item=store.items().get(itemId);
        if(item==null || item.getStatus()!=Item.Status.OPEN || item.getType()!=Item.Type.FOUND) {
            System.out.println("That found report is unavailable.");return;
        }
        if(item.getOwnerId().equals(currentUser.getId())) {
            System.out.println("You cannot claim your own found report.");return;
        }
        String proof=readLine("Private identifying detail only the owner would know: ");
        if(proof.isBlank()){System.out.println("Claim proof cannot be empty.");return;}
        String id="C"+String.format("%04d",claimSeq.getAndIncrement());
        Claim claim=new Claim(id,itemId,currentUser.getId(),proof);
        synchronized(store){store.addClaim(claim); item.setStatus(Item.Status.CLAIMED);}
        PersistenceManager.save(store);
        JdbcHistoryManager.recordEvent("CLAIM_SUBMITTED", id,
                "Claim submitted for item " + itemId + " by user " + currentUser.getId());
        notifications.publish("New claim "+id+" submitted for item "+itemId+". Admin review required.");
        System.out.println("Claim submitted with ID "+id+". An admin will review it.");
    }

    private static void myRecords() {
        System.out.println("\nMy item reports:");
        store.items().values().stream().filter(i->i.getOwnerId().equals(currentUser.getId())).forEach(System.out::println);
        System.out.println("My claims:");
        store.claims().values().stream().filter(c->c.getClaimantId().equals(currentUser.getId())).forEach(System.out::println);
    }

    private static void adminMenu() {
        boolean back=false;
        while(!back) {
            System.out.println("\n--- Admin Menu ---");
            System.out.println("1. View all items  2. View pending claims  3. Review claim");
            System.out.println("4. View date-wise reports  5. Sort items by date");
            System.out.println("6. View MySQL activity history  0. Logout");
            switch(readInt("Choose: ")) {
                case 1 -> store.items().values().forEach(System.out::println);
                case 2 -> store.claims().values().stream().filter(c->c.getStatus()==Claim.Status.PENDING).forEach(System.out::println);
                case 3 -> reviewClaim();
                case 4 -> dateWiseReports();
                case 5 -> {
                    // TreeSet uses Item.compareTo; PriorityQueue demonstrates priority ordering.
                    PriorityQueue<Item> priority=new PriorityQueue<>(store.sortedItems());
                    while(!priority.isEmpty()) System.out.println(priority.poll());
                }
                case 6 -> JdbcHistoryManager.showHistory();
                case 0 -> back=true;
                default -> System.out.println("Invalid option.");
            }
        }
    }

    private static void reviewClaim() {
        String id=readLine("Claim ID: ").toUpperCase();
        Claim claim=store.claims().get(id);
        if(claim==null || claim.getStatus()!=Claim.Status.PENDING){System.out.println("Pending claim not found.");return;}
        System.out.println(claim);
        System.out.println("Private proof: "+claim.getProof());
        int choice=readInt("1. Approve  2. Reject: ");
        synchronized(store) {
            Item item=store.items().get(claim.getItemId());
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
                            break;
                        }
                    }
                    item.setStatus(Item.Status.RETURNED);
                }
                notifications.publish("Claim "+id+" approved. Item marked as returned.");
            } else if(choice==2) {
                claim.setStatus(Claim.Status.REJECTED);
                if(item!=null)item.setStatus(Item.Status.OPEN);
                notifications.publish("Claim "+id+" rejected.");
            } else {System.out.println("No change made.");return;}
        }
        PersistenceManager.save(store);
        String eventType = claim.getStatus() == Claim.Status.APPROVED
                ? "CLAIM_APPROVED" : "CLAIM_REJECTED";
        JdbcHistoryManager.recordEvent(eventType, id,
                "Admin reviewed claim for item " + claim.getItemId()
                        + "; resulting item status=" + store.items().get(claim.getItemId()).getStatus());
        System.out.println("Claim review completed.");
    }

    private static void dateWiseReports() {
        LocalDate date=readDate("Enter date (YYYY-MM-DD): ");
        List<Item> list=store.itemsOn(date);
        if(list.isEmpty())System.out.println("No reports on this date.");
        else list.forEach(System.out::println);
    }

    private static int readInt(String prompt) {
        while(true) {
            System.out.print(prompt);
            try{return Integer.parseInt(sc.nextLine().trim());}
            catch(NumberFormatException e){System.out.println("Please enter a number.");}
        }
    }
    private static String readLine(String prompt){System.out.print(prompt);return sc.nextLine().trim();}
    private static LocalDate readDate(String prompt) {
        while(true) {
            try{return LocalDate.parse(readLine(prompt));}
            catch(Exception e){System.out.println("Use the format YYYY-MM-DD.");}
        }
    }
    private static void shutdown() {
        matchingService.shutdown();
        notifications.shutdown();
        matchingThread.interrupt();
        notificationThread.interrupt();
        try {matchingThread.join(1000); notificationThread.join(1000);}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
        PersistenceManager.save(store);
    }
}
