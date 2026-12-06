package com.zjgsu.wch.loan.service;

import com.zjgsu.wch.loan.config.LoanPolicy;
import com.zjgsu.wch.loan.exception.BusinessException;
import com.zjgsu.wch.loan.model.Loan;
import com.zjgsu.wch.loan.repository.LoanRepository;
import com.zjgsu.wch.loan.messaging.LoanCreated;
import org.springframework.context.ApplicationEventPublisher;
import java.time.LocalDate;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class LoanService {
    private final LoanRepository loans;
    private final LibraryClient client;
    private final LoanPolicy policy;
    private final ApplicationEventPublisher events;

    public LoanService(LoanRepository loans, LibraryClient client, LoanPolicy policy,
                       ApplicationEventPublisher events) {
        this.loans = loans;
        this.client = client;
        this.policy = policy;
        this.events = events;
    }

    public Loan borrow(Long readerId, Long copyId) {
        int days = policy.getDays();
        client.validateReader(readerId);
        client.borrowCopy(copyId);
        Loan loan = new Loan(readerId, copyId);
        loan.dueAt = loan.borrowedAt.plusDays(days);
        Loan saved = loans.save(loan);
        events.publishEvent(new LoanCreated(java.util.UUID.randomUUID().toString(),
                "LoanCreated", saved.id, saved.readerId, saved.copyId, saved.dueAt.toString()));
        return saved;
    }

    public Loan returnBook(Long id) {
        Loan loan = find(id);
        if (loan.returnedAt != null) {
            throw new BusinessException(HttpStatus.CONFLICT, "借阅已归还");
        }
        client.returnCopy(loan.copyId);
        loan.returnedAt = LocalDate.now();
        return loans.save(loan);
    }

    @Transactional(readOnly = true)
    public Loan find(Long id) {
        return loans.findById(id)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "借阅记录不存在"));
    }

    @Transactional(readOnly = true)
    public List<Loan> all() {
        return loans.findAll();
    }

    @Transactional(readOnly = true)
    public List<Loan> findByReaderId(Long readerId) {
        return loans.findByReaderId(readerId);
    }
}
