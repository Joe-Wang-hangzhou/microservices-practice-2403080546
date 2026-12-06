package com.zjgsu.wch.reader.messaging;

import com.zjgsu.wch.reader.exception.BusinessException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/readers/{readerId}/reminders")
public class LoanReminderController {
    private final LoanReminderRepository reminders;

    public LoanReminderController(LoanReminderRepository reminders) {
        this.reminders = reminders;
    }

    @GetMapping
    public List<LoanReminder> list(@PathVariable Long readerId,
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Auth-User-Id", required = false) String userId) {
        if (!"ADMIN".equals(role)
                && !("READER".equals(role) && readerId.toString().equals(userId))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "只能查看自己的借阅提醒");
        }
        return reminders.findByReaderIdOrderByCreatedAtDesc(readerId);
    }
}
