package com.zjgsu.wch.loan.messaging;

public record LoanCreated(String eventId, String eventType, Long loanId,
                          Long readerId, Long copyId, String dueAt) {}
