package lostlink;

import java.util.*;

public class MatchingService implements Runnable {
    private final DataStore store;
    private final NotificationCenter notifications;
    private volatile boolean running=true;

    public MatchingService(DataStore store, NotificationCenter notifications) {
        this.store=store; this.notifications=notifications;
    }
    @Override public void run() {
        while(running && !Thread.currentThread().isInterrupted()) {
            String newItemId;
            synchronized(store) {
                newItemId=store.pendingTaskIds().pollFirst();
            }
            if(newItemId==null) {
                try { Thread.sleep(300); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); break; }
                continue;
            }
            Item newItem;
            List<Item> snapshot;
            synchronized(store) {
                newItem=store.items().get(newItemId);
                snapshot=new ArrayList<>(store.items().values());
            }
            if(newItem==null) continue;
            for(Item candidate:snapshot) {
                if(!candidate.getId().equals(newItem.getId()) && newItem.matches(candidate)) {
                    User reporter=store.users().get(candidate.getOwnerId());
                    User submitter=store.users().get(newItem.getOwnerId());
                    notifications.publish("Possible match: "+newItem.getName()+" ("+newItem.getId()
                            +") may match "+candidate.getName()+" ("+candidate.getId()+"). "
                            +"Reports: "+(submitter==null?"unknown":submitter.getName())+" / "
                            +(reporter==null?"unknown":reporter.getName()));
                }
            }
        }
    }
    public void shutdown(){running=false;}
}
