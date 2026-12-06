package com.zjgsu.wch.reader.messaging;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Component
public class LoanReminderConsumer {
    private static final Logger log = LoggerFactory.getLogger(LoanReminderConsumer.class);
    private final LoanReminderRepository reminders;
    private final ObjectMapper json;

    public LoanReminderConsumer(LoanReminderRepository reminders, ObjectMapper json) {
        this.reminders = reminders;
        this.json = json;
    }

    public record LoanCreated(String eventId, String eventType, Long loanId,
                              Long readerId, Long copyId, String dueAt) {}

    @Bean
    Declarables reminderTopology() {
        var exchange = new DirectExchange("library.loan.events", true, false);
        var queue = QueueBuilder.durable("library.reader.loan-reminders")
                .deadLetterExchange("library.loan.dead")
                .deadLetterRoutingKey("loan.failed").build();
        var dead = new DirectExchange("library.loan.dead", true, false);
        var failed = new Queue("library.reader.loan-reminders.failed", true);
        return new Declarables(exchange, queue, dead, failed,
                BindingBuilder.bind(queue).to(exchange).with("loan.created"),
                BindingBuilder.bind(failed).to(dead).with("loan.failed"));
    }

    @RabbitListener(queues = "library.reader.loan-reminders")
    @Transactional
    public void receive(Message message) {
        try {
            LoanCreated event = json.readValue(message.getBody(), LoanCreated.class);
            if (!"LoanCreated".equals(event.eventType()) || event.eventId() == null
                    || event.loanId() == null || event.readerId() == null || event.dueAt() == null) {
                throw new IllegalArgumentException("Invalid LoanCreated event");
            }
            if (reminders.existsById(event.eventId())) {
                log.info("LOAN_EVENT_DUPLICATE eventId={}", event.eventId());
                return;
            }
            var reminder = new LoanReminder();
            reminder.eventId = event.eventId();
            reminder.loanId = event.loanId();
            reminder.readerId = event.readerId();
            reminder.dueAt = event.dueAt();
            reminder.message = "借阅成功，请于 " + event.dueAt() + " 前归还图书";
            reminder.createdAt = Instant.now();
            reminders.saveAndFlush(reminder);
            log.info("LOAN_EVENT_CONSUMED eventId={} loanId={} reminder={}",
                    event.eventId(), event.loanId(), reminder.message);
        } catch (RuntimeException ex) {
            log.error("LOAN_EVENT_CONSUME_FAILED; retry then dead-letter", ex);
            throw ex;
        }
    }
}
