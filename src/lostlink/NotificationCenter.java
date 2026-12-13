package lostlink;

import java.util.LinkedList;
import java.util.Queue;

public class NotificationCenter implements Runnable {
    private final Queue<String> messages = new LinkedList<>();
    private boolean running = true;   // only read/written while holding this object's lock

    // Producer: synchronized block protects the shared queue.
    public synchronized void publish(String message) {
        if (message == null || !running) return;
        messages.add(message);
        notifyAll(); // wake waiting consumer(s)
    }

    // Consumer: guarded wait loop prevents missed/spurious wake-ups.
    @Override public void run() {
        while(true) {
            String message;
            synchronized(this) {
                while(messages.isEmpty() && running) {
                    try { wait(); }
                    catch(InterruptedException e) {
                        Thread.currentThread().interrupt();
                        running=false;
                    }
                }
                // Messages that were queued just before shutdown are still delivered.
                if(messages.isEmpty()) break;
                message=messages.poll();
            }
            if(message!=null) System.out.println("\n[BACKGROUND NOTIFICATION] "+message);
        }
    }
    public synchronized void shutdown() {
        running=false;
        notifyAll();
    }
}
