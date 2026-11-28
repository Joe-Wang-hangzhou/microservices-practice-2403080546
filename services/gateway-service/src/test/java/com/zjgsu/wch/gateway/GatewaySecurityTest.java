package com.zjgsu.wch.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.json.JsonParserFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GatewaySecurityTest {
    private static final ExecutorService SERVER_POOL = Executors.newCachedThreadPool();
    private static final HttpServer echoBackend;

    static {
        try {
            echoBackend = createEchoBackend();
        } catch (IOException ex) {
            throw new RuntimeException(ex);
        }
    }

    private static HttpServer createEchoBackend() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(SERVER_POOL);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            var h = exchange.getRequestHeaders();
            String json = String.format(
                    "{\"method\":\"%s\",\"path\":\"%s\",\"userId\":\"%s\",\"username\":\"%s\",\"role\":\"%s\",\"internalToken\":\"%s\",\"internalCaller\":\"%s\"}",
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    nullToEmpty(h.getFirst("X-Auth-User-Id")),
                    nullToEmpty(h.getFirst("X-Auth-Username")),
                    nullToEmpty(h.getFirst("X-Auth-Role")),
                    nullToEmpty(h.getFirst("X-Internal-Token")),
                    nullToEmpty(h.getFirst("X-Internal-Caller")));
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    @LocalServerPort
    int port;

    @Value("${app.jwt.secret}")
    String jwtSecret;

    @Value("${app.jwt.issuer}")
    String jwtIssuer;

    @Value("${app.internal.token}")
    String internalToken;

    @MockitoBean
    ReactiveDiscoveryClient reactiveDiscoveryClient;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setupDiscovery() {
        int backendPort = echoBackend.getAddress().getPort();
        for (String serviceId : List.of("reader-service", "book-service", "loan-service")) {
            when(reactiveDiscoveryClient.getInstances(serviceId)).thenReturn(Flux.just(
                    new DefaultServiceInstance(serviceId + "-1", serviceId, "127.0.0.1", backendPort, false)));
        }
    }

    @AfterAll
    static void tearDown() {
        echoBackend.stop(0);
        SERVER_POOL.shutdownNow();
    }

    private String issueJwt(Long uid, String username, String role, Instant expiration) {
        return Jwts.builder()
                .issuer(jwtIssuer)
                .subject(username)
                .claim("uid", uid)
                .claim("role", role)
                .issuedAt(new Date())
                .expiration(Date.from(expiration))
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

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
    void healthAndPublicLoginStripSpoofedHeaders() throws Exception {
        assertThat(send("GET", "/api/health", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);

        var loginResp = send(
                "POST",
                "/api/auth/login",
                "{\"username\":\"reader\",\"password\":\"Reader@123456\"}",
                "X-Auth-Role", "ADMIN",
                "X-Auth-User-Id", "1",
                "X-Internal-Token", "forged");
        assertThat(loginResp.statusCode()).isEqualTo(200);
        var echo = parseJson(loginResp.body());
        assertThat(echo.get("role")).isEqualTo("");
        assertThat(echo.get("userId")).isEqualTo("");
        assertThat(echo.get("internalToken")).isEqualTo(internalToken);
        assertThat(echo.get("internalCaller")).isEqualTo("gateway-service");
    }

    @Test
    void rejectsMissingTamperedAndExpiredTokens() throws Exception {
        assertThat(send(
                "GET",
                "/api/books",
                null,
                "X-Auth-Role", "ADMIN",
                "X-Internal-Token", "forged").statusCode()).isEqualTo(401);

        String validReaderJwt = issueJwt(10L, "reader", "READER", Instant.now().plusSeconds(3600));
        String tamperedJwt = validReaderJwt.substring(0, validReaderJwt.length() - 4) + "abcd";
        assertThat(send(
                "GET",
                "/api/books",
                null,
                "Authorization", "Bearer " + tamperedJwt).statusCode()).isEqualTo(401);

        String expiredJwt = issueJwt(10L, "reader", "READER", Instant.now().minusSeconds(60));
        assertThat(send(
                "GET",
                "/api/books",
                null,
                "Authorization", "Bearer " + expiredJwt).statusCode()).isEqualTo(401);
    }

    @Test
    void overwritesSpoofedHeadersAndEnforcesRoleChecksAcrossRoutes() throws Exception {
        String readerJwt = issueJwt(10L, "reader", "READER", Instant.now().plusSeconds(3600));
        String adminJwt = issueJwt(1L, "admin", "ADMIN", Instant.now().plusSeconds(3600));

        var readerBooks = send(
                "GET",
                "/api/books",
                null,
                "Authorization", "Bearer " + readerJwt,
                "X-Auth-Role", "ADMIN",
                "X-Auth-User-Id", "999",
                "X-Auth-Username", "spoofed",
                "X-Internal-Token", "forged");
        assertThat(readerBooks.statusCode()).isEqualTo(200);
        var echo = parseJson(readerBooks.body());
        assertThat(echo.get("role")).isEqualTo("READER");
        assertThat(echo.get("userId")).isEqualTo("10");
        assertThat(echo.get("username")).isEqualTo("reader");
        assertThat(echo.get("internalToken")).isEqualTo(internalToken);
        assertThat(echo.get("internalCaller")).isEqualTo("gateway-service");

        assertThat(send(
                "POST",
                "/api/books",
                "{}",
                "Authorization", "Bearer " + readerJwt,
                "X-Auth-Role", "ADMIN").statusCode()).isEqualTo(403);
        assertThat(send(
                "GET",
                "/api/readers",
                null,
                "Authorization", "Bearer " + readerJwt).statusCode()).isEqualTo(403);
        assertThat(send(
                "POST",
                "/api/readers",
                "{}",
                "Authorization", "Bearer " + readerJwt).statusCode()).isEqualTo(403);
        assertThat(send(
                "GET",
                "/api/loans",
                null,
                "Authorization", "Bearer " + readerJwt).statusCode()).isEqualTo(403);

        for (String[] req : List.of(
                new String[]{"POST", "/api/books", "{}"},
                new String[]{"GET", "/api/readers", null},
                new String[]{"POST", "/api/readers", "{}"},
                new String[]{"GET", "/api/loans", null})) {
            var adminResp = send(req[0], req[1], req[2], "Authorization", "Bearer " + adminJwt);
            assertThat(adminResp.statusCode()).isEqualTo(200);
            assertThat(parseJson(adminResp.body()).get("role")).isEqualTo("ADMIN");
        }
    }
}
