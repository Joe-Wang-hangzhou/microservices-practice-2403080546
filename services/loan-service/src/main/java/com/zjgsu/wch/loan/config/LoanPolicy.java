package com.zjgsu.wch.loan.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

@Component
@RefreshScope
public class LoanPolicy {
    private final int days;

    public LoanPolicy(@Value("${library.loan-days:30}") int days) {
        if (days < 1 || days > 365) {
            throw new IllegalArgumentException("library.loan-days must be between 1 and 365");
        }
        this.days = days;
    }

    public int getDays() {
        return days;
    }
}
