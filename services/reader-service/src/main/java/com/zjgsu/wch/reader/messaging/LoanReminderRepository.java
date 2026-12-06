package com.zjgsu.wch.reader.messaging;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LoanReminderRepository extends JpaRepository<LoanReminder, String> {
    List<LoanReminder> findByReaderIdOrderByCreatedAtDesc(Long readerId);
}
