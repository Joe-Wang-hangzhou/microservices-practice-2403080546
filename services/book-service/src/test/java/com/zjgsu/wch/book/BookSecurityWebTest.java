package com.zjgsu.wch.book;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import com.zjgsu.wch.book.service.BookService;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BookSecurityWebTest {
    @LocalServerPort
    int port;

    @Value("${app.internal.token}")
    String internalToken;

    @Autowired
    BookService bookService;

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
    void rejectsDirectBypassAndEnforcesBookPermissions() throws Exception {
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/api/books", null, "X-Auth-Role", "ADMIN").statusCode()).isEqualTo(403);
        assertThat(send("GET", "/api/books", null, "X-Internal-Token", internalToken).statusCode()).isEqualTo(401);

        var isbn = "SEC-" + UUID.randomUUID().toString().substring(0, 8);
        var readerCreate = send(
                "POST",
                "/api/books",
                "{\"title\":\"越权图书\",\"author\":\"测试\",\"isbn\":\"" + isbn + "\"}",
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER");
        assertThat(readerCreate.statusCode()).isEqualTo(403);

        var adminCreate = send(
                "POST",
                "/api/books",
                "{\"title\":\"安全图书\",\"author\":\"测试\",\"isbn\":\"" + isbn + "\"}",
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "ADMIN");
        assertThat(adminCreate.statusCode()).isEqualTo(201);
        long bookId = ((Number) JsonParserFactory.getJsonParser().parseMap(adminCreate.body()).get("id")).longValue();
        long copyId = bookService.copies().stream()
                .filter(c -> c.getBook().getId().equals(bookId))
                .findFirst()
                .orElseThrow()
                .getId();

        assertThat(send(
                "GET",
                "/api/books",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER").statusCode()).isEqualTo(200);

        assertThat(send(
                "POST",
                "/api/copies/" + copyId + "/borrow",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-Role", "READER").statusCode()).isEqualTo(403);

        assertThat(send(
                "POST",
                "/api/copies/" + copyId + "/borrow",
                null,
                "X-Internal-Token", internalToken,
                "X-Internal-Caller", "loan-service").statusCode()).isEqualTo(200);
    }
}
