package lostlink;

import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

public class MatchingService implements Runnable {
    private final DataStore store;
    private final NotificationCenter notifications;
    private volatile boolean running=true;

    /** One suggested match with a score (higher = more similar). */
    public record ScoredMatch(Item item, int score) { }

    public MatchingService(DataStore store, NotificationCenter notifications) {
        this.store=store; this.notifications=notifications;
    }

    @Override public void run() {
        while(running && !Thread.currentThread().isInterrupted()) {
            String newItemId;
            try {
                // Sleeps until a report is queued (wait/notify inside DataStore) instead of polling.
                newItemId=store.takePendingTask(1000);
            } catch(InterruptedException e) { Thread.currentThread().interrupt(); break; }
            if(newItemId==null) continue;
            try { process(newItemId); }
            catch(RuntimeException e) {   // one bad record must never stop the worker
                System.out.println("[matching-worker] skipped "+newItemId+": "+e);
            }
        }
    }

    private void process(String newItemId) {
        record Found(Item candidate, String submitter, String reporter) { }
        Item newItem;
        List<Found> found=new ArrayList<>();
        synchronized(store) {   // read everything in one consistent step
            newItem=store.items().get(newItemId);
            if(newItem==null) return;
            for(Item candidate:store.items().values()) {
                if(!candidate.getId().equals(newItem.getId()) && newItem.matches(candidate)) {
                    User reporter=store.users().get(candidate.getOwnerId());
                    User submitter=store.users().get(newItem.getOwnerId());
                    found.add(new Found(candidate,submitter==null?"unknown":submitter.getName(),
                            reporter==null?"unknown":reporter.getName()));
                }
            }
        }
        for(Found f:found) {
            Item candidate=f.candidate();
            notifications.publish("Possible match: "+newItem.getName()+" ("+newItem.getId()
                    +") may match "+candidate.getName()+" ("+candidate.getId()+"). "
                    +"Reports: "+f.submitter()+" / "+f.reporter());
            // Also keep a personal message in each owner's inbox (still there after a restart).
            store.addNotice(newItem.getOwnerId(),"Possible match for your "+newItem.getType()+" report "
                    +newItem.getId()+" ("+newItem.getName()+"): "+candidate.getType()+" report "
                    +candidate.getId()+" ("+candidate.getName()+") at "+candidate.getLocation()+".");
            if(!candidate.getOwnerId().equals(newItem.getOwnerId())) {
                store.addNotice(candidate.getOwnerId(),"Possible match for your "+candidate.getType()+" report "
                        +candidate.getId()+" ("+candidate.getName()+"): "+newItem.getType()+" report "
                        +newItem.getId()+" ("+newItem.getName()+") at "+newItem.getLocation()+".");
            }
        }
    }
    public void shutdown(){running=false;}

    /**
     * Ranks open reports of the opposite type by how well they fit the given report.
     * Uses streams; the existing Item.matches() rule is left unchanged and is still what the background thread uses.
     */
    public static List<ScoredMatch> rankMatches(Item target, Collection<Item> all) {
        return all.stream()
                .filter(c -> !c.getId().equals(target.getId()))
                .filter(c -> c.getType()!=target.getType())
                .filter(c -> c.getStatus()==Item.Status.OPEN && target.getStatus()==Item.Status.OPEN)
                .map(c -> new ScoredMatch(c, score(target, c)))
                .filter(m -> m.score() >= 3)
                .sorted(Comparator.comparingInt(ScoredMatch::score).reversed()
                        .thenComparing(m -> m.item().getDate(), Comparator.reverseOrder())
                        .thenComparing(m -> m.item().getId()))
                .collect(Collectors.toList());
    }

    private static int score(Item a, Item b) {
        int score=0;
        String nameA=a.getName().toLowerCase(), nameB=b.getName().toLowerCase();
        if(a.getCategory().equalsIgnoreCase(b.getCategory())) score+=3;
        if(nameA.contains(nameB) || nameB.contains(nameA)) score+=3;
        else if(sharesWord(nameA,nameB)) score+=2;
        if(a.getDescription().toLowerCase().contains(nameB)) score+=1;
        if(b.getDescription().toLowerCase().contains(nameA)) score+=1;
        String locA=a.getLocation().toLowerCase(), locB=b.getLocation().toLowerCase();
        if(locA.contains(locB) || locB.contains(locA)) score+=1;
        long days=Math.abs(ChronoUnit.DAYS.between(a.getDate(), b.getDate()));
        if(days<=7) score+=2; else if(days<=30) score+=1;
        return score;
    }
    private static boolean sharesWord(String a, String b) {
        Set<String> wordsA=new HashSet<>(Arrays.asList(a.split("\\W+")));
        for(String w:b.split("\\W+")) if(w.length()>=3 && wordsA.contains(w)) return true;
        return false;
    }
}
