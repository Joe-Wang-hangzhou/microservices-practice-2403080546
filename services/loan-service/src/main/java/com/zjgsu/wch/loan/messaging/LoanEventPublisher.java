package com.zjgsu.wch.loan.messaging;

import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

@Component
public class LoanEventPublisher {
    private static final Logger log = LoggerFactory.getLogger(LoanEventPublisher.class);
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;

    public LoanEventPublisher(RabbitTemplate rabbit, ObjectMapper json) {
        this.rabbit = rabbit;
        this.json = json;
    }

    @Bean
    DirectExchange loanExchange() {
        return new DirectExchange("library.loan.events", true, false);
    }

    @TransactionalEventListener
    public void send(LoanCreated event) {
        try {
            byte[] body = json.writeValueAsString(event).getBytes(StandardCharsets.UTF_8);
            rabbit.invoke(channel -> {
                channel.send("library.loan.events", "loan.created",
                        MessageBuilder.withBody(body).setContentType("application/json")
                                .setDeliveryMode(MessageDeliveryMode.PERSISTENT).build());
                channel.waitForConfirmsOrDie(5000);
                return null;
            });
            log.info("LOAN_EVENT_SENT eventId={} loanId={} readerId={}",
                    event.eventId(), event.loanId(), event.readerId());
        } catch (Exception ex) {
            log.error("LOAN_EVENT_SEND_FAILED eventId={} loanId={}; loan already committed",
                    event.eventId(), event.loanId(), ex);
        }
    }
}
