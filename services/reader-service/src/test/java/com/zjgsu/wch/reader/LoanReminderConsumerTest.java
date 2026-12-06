package com.zjgsu.wch.reader;

import com.zjgsu.wch.reader.messaging.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoanReminderConsumerTest {
    private final LoanReminderRepository repository = mock(LoanReminderRepository.class);
    private final LoanReminderConsumer consumer = new LoanReminderConsumer(repository, JsonMapper.builder().build());

    private Message message(String eventType) {
        return new Message(("""
                {"eventId":"event-11","eventType":"%s","loanId":11,
                 "readerId":1,"copyId":8,"dueAt":"2027-01-05"}
                """.formatted(eventType)).getBytes(StandardCharsets.UTF_8), new MessageProperties());
    }

    @Test
    void savesReminderAndSkipsRedelivery() {
        when(repository.existsById("event-11")).thenReturn(false, true);
        consumer.receive(message("LoanCreated"));
        consumer.receive(message("LoanCreated"));
        var saved = ArgumentCaptor.forClass(LoanReminder.class);
        verify(repository, times(1)).saveAndFlush(saved.capture());
        assertThat(saved.getValue().loanId).isEqualTo(11L);
        assertThat(saved.getValue().message).contains("2027-01-05");
    }

    @Test
    void rejectsUnknownEventsSoListenerCanRetry() {
        assertThatThrownBy(() -> consumer.receive(message("UnknownEvent")))
                .isInstanceOf(IllegalArgumentException.class);
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void propagatesDatabaseFailureInsteadOfAcknowledgingSuccess() {
        when(repository.saveAndFlush(any())).thenThrow(new IllegalStateException("database unavailable"));
        assertThatThrownBy(() -> consumer.receive(message("LoanCreated")))
                .isInstanceOf(IllegalStateException.class);
    }
}
