package com.zjgsu.wch.loan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.zjgsu.wch.loan.model.Loan;
import com.zjgsu.wch.loan.service.LoanService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LoanSecurityWebTest {
    @LocalServerPort
    int port;

    @Value("${app.internal.token}")
    String internalToken;

    @MockitoBean
    LoanService loanService;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String body, String... headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        builder.method(method, publisher);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void rejectsDirectBypassAndEnforcesLoanPermissions() throws Exception {
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/loans", null, "X-Auth-Role", "ADMIN").statusCode()).isEqualTo(403);
        assertThat(send("GET", "/api/loans", null, "X-Internal-Token", internalToken).statusCode()).isEqualTo(401);

        Loan ownLoan = new Loan(10L, 100L);
        ownLoan.id = 5L;
        Loan otherLoan = new Loan(99L, 101L);
        otherLoan.id = 6L;

        when(loanService.all()).thenReturn(List.of(ownLoan, otherLoan));
        when(loanService.findByReaderId(10L)).thenReturn(List.of(ownLoan));
        when(loanService.find(5L)).thenReturn(ownLoan);
        when(loanService.find(6L)).thenReturn(otherLoan);
        when(loanService.borrow(10L, 100L)).thenReturn(ownLoan);
        when(loanService.returnBook(5L)).thenReturn(ownLoan);

        assertThat(send(
                "GET",
                "/api/loans",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(403);

        assertThat(send(
                "GET",
                "/api/loans",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "ADMIN",
                "X-Auth-User-Id", "1").statusCode()).isEqualTo(200);

        assertThat(send(
                "GET",
                "/api/loans/my",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(200);

        assertThat(send(
                "POST",
                "/api/loans",
                "{\"readerId\":99,\"copyId\":100}",
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(403);

        assertThat(send(
                "POST",
                "/api/loans",
                "{\"readerId\":10,\"copyId\":100}",
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(201);

        assertThat(send(
                "GET",
                "/api/loans/6",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(403);

        assertThat(send(
                "GET",
                "/api/loans/5",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(200);

        assertThat(send(
                "POST",
                "/api/loans/6/return",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(403);

        assertThat(send(
                "POST",
                "/api/loans/5/return",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER",
                "X-Auth-User-Id", "10").statusCode()).isEqualTo(200);
    }
}
