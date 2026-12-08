package lostlink;

import java.util.LinkedList;
import java.util.Queue;

public class NotificationCenter implements Runnable {
    private final Queue<String> messages = new LinkedList<>();
    private boolean running = true;

    // Producer: synchronized block protects the shared queue.
    public synchronized void publish(String message) {
        messages.add(message);
        notifyAll(); // wake waiting consumer(s)
    }

    // Consumer: guarded wait loop prevents missed/spurious wake-ups.
    @Override public void run() {
        while(running) {
            String message;
            synchronized(this) {
                while(messages.isEmpty() && running) {
                    try { wait(); }
                    catch(InterruptedException e) {
                        Thread.currentThread().interrupt();
                        running=false;
                    }
                }
                if(!running) break;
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
