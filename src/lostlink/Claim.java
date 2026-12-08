package lostlink;

import java.io.Serializable;
import java.time.LocalDateTime;

public class Claim implements Serializable, Comparable<Claim> {
    private static final long serialVersionUID = 1L;
    public enum Status { PENDING, APPROVED, REJECTED }
    private final String id, itemId, claimantId, proof;
    private final LocalDateTime submittedAt;
    private Status status;

    public Claim(String id, String itemId, String claimantId, String proof) {
        this.id=id; this.itemId=itemId; this.claimantId=claimantId; this.proof=proof;
        this.submittedAt=LocalDateTime.now(); this.status=Status.PENDING;
    }
    public String getId(){return id;}
    public String getItemId(){return itemId;}
    public String getClaimantId(){return claimantId;}
    public String getProof(){return proof;}
    public Status getStatus(){return status;}
    public void setStatus(Status status){this.status=status;}
    public LocalDateTime getSubmittedAt(){return submittedAt;}
    @Override public int compareTo(Claim c){ return submittedAt.compareTo(c.submittedAt); }
    @Override public String toString(){
        return id+" | item="+itemId+" | claimant="+claimantId+" | "+status+" | "+submittedAt;
    }
}
