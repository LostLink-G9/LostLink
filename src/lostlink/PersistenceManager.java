package lostlink;

import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public final class PersistenceManager {
    private static final String DEFAULT_FILE_NAME = "lostlink-data.ser";
    private PersistenceManager(){}

    /** The data file. Can be changed with -Dlostlink.data=somefile.ser (used by the automated tests). */
    private static Path dataPath() { return Paths.get(System.getProperty("lostlink.data", DEFAULT_FILE_NAME)); }

    public static DataStore load() {
        Path path=dataPath();
        if(!Files.exists(path)) return new DataStore();
        try(ObjectInputStream in=new ObjectInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            Object obj=in.readObject();
            if(obj instanceof DataStore ds) return ds;
            System.out.println("Saved data file has an unexpected format.");
        } catch(IOException | ClassNotFoundException | ClassCastException e) {
            System.out.println("Could not load saved data: "+e.getMessage());
        }
        // Do NOT silently overwrite a file we could not read: move it aside so nothing is lost.
        quarantine(path);
        return new DataStore();
    }

    private static void quarantine(Path path) {
        String stamp=LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path target=path.resolveSibling(path.getFileName()+".corrupt-"+stamp);
        try {
            Files.move(path,target,StandardCopyOption.REPLACE_EXISTING);
            System.out.println("The unreadable file was kept as "+target+"; starting with an empty store.");
        } catch(IOException e) {
            System.out.println("Starting with an empty store (could not keep a copy: "+e.getMessage()+").");
        }
    }

    /**
     * Saves the store. It writes to a temporary file first and then swaps it in, so a crash in the middle of
     * saving can never leave a half-written data file. The previous file is kept as ".bak".
     * @return true if the data was saved
     */
    public static boolean save(DataStore store) {
        synchronized(store) {
            Path path=dataPath();
            Path dir=path.toAbsolutePath().getParent();
            Path temp=null;
            try {
                temp=Files.createTempFile(dir,"lostlink-",".tmp");
                try(ObjectOutputStream out=new ObjectOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                    out.writeObject(store);
                }
                if(Files.exists(path)) {
                    Files.copy(path,path.resolveSibling(path.getFileName()+".bak"),StandardCopyOption.REPLACE_EXISTING);
                }
                try { Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
                catch(AtomicMoveNotSupportedException e) { Files.move(temp,path,StandardCopyOption.REPLACE_EXISTING); }
                return true;
            } catch(IOException e) {
                System.out.println("Warning: data could not be saved: "+e.getMessage());
                if(temp!=null) try { Files.deleteIfExists(temp); } catch(IOException ignored) { }
                return false;
            }
        }
    }
}
