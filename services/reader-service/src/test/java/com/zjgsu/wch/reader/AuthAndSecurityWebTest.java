package com.zjgsu.wch.reader;

import static org.assertj.core.api.Assertions.assertThat;

import com.zjgsu.wch.reader.repository.ReaderRepository;
import com.zjgsu.wch.reader.security.JwtService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AuthAndSecurityWebTest {
    @LocalServerPort
    int port;

    @Value("${app.internal.token}")
    String internalToken;

    @Autowired
    ReaderRepository readers;

    @Autowired
    BCryptPasswordEncoder encoder;

    @Autowired
    JwtService jwtService;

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

    private static Map<String, Object> parseJson(String body) {
        return JsonParserFactory.getJsonParser().parseMap(body);
    }

    @Test
    void rejectsDirectBypassWithoutInternalTokenAndAllowsHealth() throws Exception {
        var health = send("GET", "/actuator/health", null);
        assertThat(health.statusCode()).isEqualTo(200);

        var bypassed = send("GET", "/api/readers", null, "X-Auth-Role", "ADMIN");
        assertThat(bypassed.statusCode()).isEqualTo(403);
        assertThat(bypassed.body()).contains("禁止绕过网关");
    }

    @Test
    void seededAccountsUseBcryptHashesAndIssueValidJwt() throws Exception {
        var admin = readers.findByUsername("admin").orElseThrow();
        var reader = readers.findByUsername("reader").orElseThrow();
        assertThat(admin.passwordHash).startsWith("$2a$");
        assertThat(reader.passwordHash).startsWith("$2a$");
        assertThat(encoder.matches("Admin@123456", admin.passwordHash)).isTrue();
        assertThat(encoder.matches("Reader@123456", reader.passwordHash)).isTrue();

        var wrongLogin = send(
                "POST",
                "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"wrongpass\"}",
                "X-Internal-Token", internalToken);
        assertThat(wrongLogin.statusCode()).isEqualTo(401);

        var adminLogin = send(
                "POST",
                "/api/auth/login",
                "{\"username\":\"admin\",\"password\":\"Admin@123456\"}",
                "X-Internal-Token", internalToken);
        assertThat(adminLogin.statusCode()).isEqualTo(200);
        assertThat(adminLogin.body()).doesNotContain("passwordHash");
        var loginMap = parseJson(adminLogin.body());
        String token = (String) loginMap.get("accessToken");
        var principal = jwtService.parseAndVerify(token);
        assertThat(principal.username()).isEqualTo("admin");
        assertThat(principal.role()).isEqualTo("ADMIN");

        var meOk = send(
                "GET",
                "/api/auth/me",
                null,
                "X-Internal-Token", internalToken,
                "Authorization", "Bearer " + token);
        assertThat(meOk.statusCode()).isEqualTo(200);
        assertThat(parseJson(meOk.body()).get("role")).isEqualTo("ADMIN");

        String tampered = token.substring(0, token.length() - 4) + "xxxx";
        var meBad = send(
                "GET",
                "/api/auth/me",
                null,
                "X-Internal-Token", internalToken,
                "Authorization", "Bearer " + tampered);
        assertThat(meBad.statusCode()).isEqualTo(401);
    }

    @Test
    void registerHashesPasswordAssignsReaderAndEnforcesDownstreamRbac() throws Exception {
        var registered = send(
                "POST",
                "/api/auth/register",
                "{\"username\":\"newuser9\",\"password\":\"Secret123\",\"name\":\"新读者\"}",
                "X-Internal-Token", internalToken);
        assertThat(registered.statusCode()).isEqualTo(201);
        assertThat(registered.body()).doesNotContain("passwordHash").doesNotContain("Secret123");
        var regMap = parseJson(registered.body());
        assertThat(regMap.get("role")).isEqualTo("READER");
        Long newId = ((Number) regMap.get("id")).longValue();

        var stored = readers.findByUsername("newuser9").orElseThrow();
        assertThat(stored.passwordHash).startsWith("$2a$").isNotEqualTo("Secret123");
        assertThat(encoder.matches("Secret123", stored.passwordHash)).isTrue();

        var dup = send(
                "POST",
                "/api/auth/register",
                "{\"username\":\"newuser9\",\"password\":\"Secret123\",\"name\":\"重复\"}",
                "X-Internal-Token", internalToken);
        assertThat(dup.statusCode()).isEqualTo(409);

        var regLogin = send(
                "POST",
                "/api/auth/login",
                "{\"username\":\"newuser9\",\"password\":\"Secret123\"}",
                "X-Internal-Token", internalToken);
        assertThat(regLogin.statusCode()).isEqualTo(200);

        var readerListDenied = send(
                "GET",
                "/api/readers",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-User-Id", String.valueOf(newId),
                "X-Auth-Role", "READER");
        assertThat(readerListDenied.statusCode()).isEqualTo(403);

        var readerCreateDenied = send(
                "POST",
                "/api/readers",
                "{\"name\":\"越权创建\"}",
                "X-Internal-Token", internalToken,
                "X-Auth-User-Id", String.valueOf(newId),
                "X-Auth-Role", "READER");
        assertThat(readerCreateDenied.statusCode()).isEqualTo(403);

        var adminId = readers.findByUsername("admin").orElseThrow().id;
        var crossUserDenied = send(
                "GET",
                "/api/readers/" + adminId,
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-User-Id", String.valueOf(newId),
                "X-Auth-Role", "READER");
        assertThat(crossUserDenied.statusCode()).isEqualTo(403);

        var selfAllowed = send(
                "GET",
                "/api/readers/" + newId,
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-User-Id", String.valueOf(newId),
                "X-Auth-Role", "READER");
        assertThat(selfAllowed.statusCode()).isEqualTo(200);

        var loanCallerAllowed = send(
                "GET",
                "/api/readers/" + newId,
                null,
                "X-Internal-Token", internalToken,
                "X-Internal-Caller", "loan-service");
        assertThat(loanCallerAllowed.statusCode()).isEqualTo(200);

        var adminListAllowed = send(
                "GET",
                "/api/readers",
                null,
                "X-Internal-Token", internalToken,
                "X-Auth-User-Id", String.valueOf(adminId),
                "X-Auth-Role", "ADMIN");
        assertThat(adminListAllowed.statusCode()).isEqualTo(200);
    }
}
