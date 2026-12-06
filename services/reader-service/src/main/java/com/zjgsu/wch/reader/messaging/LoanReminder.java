package com.zjgsu.wch.reader.messaging;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.time.Instant;

@Entity
public class LoanReminder {
    @Id
    public String eventId;
    public Long loanId;
    public Long readerId;
    public String dueAt;
    public String message;
    public Instant createdAt;
}
