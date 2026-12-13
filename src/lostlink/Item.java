package lostlink;

import java.io.Serializable;
import java.time.LocalDate;
import java.util.Objects;

public class Item implements Serializable, Comparable<Item> {
    private static final long serialVersionUID = 1L;
    public enum Type { LOST, FOUND }
    public enum Status { OPEN, CLAIMED, RETURNED }

    // Fields that can be edited are volatile so the background matching thread always sees fresh values.
    private final String id, ownerId;
    private volatile String name, category, description, location;
    private volatile LocalDate date;
    private final Type type;
    private volatile Status status;

    public Item(String id, String ownerId, String name, String category,
                String description, String location, LocalDate date, Type type) {
        this.id=id; this.ownerId=ownerId; this.name=name; this.category=category;
        this.description=description; this.location=location; this.date=date;
        this.type=type; this.status=Status.OPEN;
    }
    public String getId(){ return id; }
    public String getOwnerId(){ return ownerId; }
    public String getName(){ return name; }
    public String getCategory(){ return category; }
    public String getDescription(){ return description; }
    public String getLocation(){ return location; }
    public LocalDate getDate(){ return date; }
    public Type getType(){ return type; }
    public Status getStatus(){ return status; }
    public void setStatus(Status status){ this.status=status; }

    /**
     * Changes the editable details of this report.
     * Call it through DataStore.updateItem(...) so the date-based indexes stay correct.
     */
    void update(String name, String category, String description, String location, LocalDate date) {
        this.name=name; this.category=category; this.description=description;
        this.location=location; this.date=date;
    }

    public boolean matches(Item other) {
        if (other == null || type == other.type || status != Status.OPEN || other.status != Status.OPEN) return false;
        boolean sameCategory = category.equalsIgnoreCase(other.category);
        boolean nameOverlap = name.toLowerCase().contains(other.name.toLowerCase())
                || other.name.toLowerCase().contains(name.toLowerCase());
        boolean descriptionOverlap = description.toLowerCase().contains(other.name.toLowerCase())
                || other.description.toLowerCase().contains(name.toLowerCase());
        return sameCategory && (nameOverlap || descriptionOverlap);
    }
    @Override public int compareTo(Item other) {
        int byDate = other.date.compareTo(date);
        return byDate != 0 ? byDate : id.compareTo(other.id);
    }
    @Override public String toString() {
        return String.format("%s | %-5s | %-18s | %-12s | %-10s | %s | %s",
                id, type, name, category, status, location, date);
    }
    @Override public boolean equals(Object o) { return o instanceof Item i && id.equals(i.id); }
    @Override public int hashCode() { return Objects.hash(id); }
}
