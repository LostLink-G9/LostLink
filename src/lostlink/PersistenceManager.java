package lostlink;

import java.io.*;
import java.nio.file.*;

public final class PersistenceManager {
    private static final String FILE_NAME = "lostlink-data.ser";
    private PersistenceManager(){}
    public static DataStore load() {
        Path path=Paths.get(FILE_NAME);
        if(!Files.exists(path)) return new DataStore();
        try(ObjectInputStream in=new ObjectInputStream(Files.newInputStream(path))) {
            Object obj=in.readObject();
            if(obj instanceof DataStore ds) return ds;
        } catch(IOException | ClassNotFoundException e) {
            System.out.println("Could not load saved data; starting with an empty store: "+e.getMessage());
        }
        return new DataStore();
    }
    public static void save(DataStore store) {
        synchronized(store) {
            try(ObjectOutputStream out=new ObjectOutputStream(Files.newOutputStream(Paths.get(FILE_NAME)))) {
                out.writeObject(store);
            } catch(IOException e) {
                System.out.println("Warning: data could not be saved: "+e.getMessage());
            }
        }
    }
}
