package com.cosine.stock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** Real concurrent registration/setup requests against PostgreSQL and Redis. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class AuthRegistrationConcurrencyFlowTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void clearRegistrationRows() {
        jdbc.update("DELETE FROM audit_logs WHERE action = 'USER_REGISTER'");
        jdbc.update("DELETE FROM users WHERE id > 0");
    }

    @Test
    void onlyOneOfTwoConcurrentRegistrationsReceivesAdmin() throws Exception {
        HttpClient first = client();
        HttpClient second = client();
        List<Resp> results = runTogether(
                () -> post(first, "/api/auth/register",
                        "{\"username\":\"race_one\",\"password\":\"secret123\"}"),
                () -> post(second, "/api/auth/register",
                        "{\"username\":\"race_two\",\"password\":\"secret123\"}"));

        assertThat(results).extracting(Resp::status).containsExactlyInAnyOrder(200, 200);
        assertThat(results.stream().map(r -> r.body().at("/data/role").asText()))
                .containsExactlyInAnyOrder("ADMIN", "USER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id > 0 AND role = 'ADMIN'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void concurrentRegistrationAndSetupShareTheSameAdminSlot() throws Exception {
        HttpClient registerClient = client();
        HttpClient setupClient = client();
        List<Resp> results = runTogether(
                () -> post(registerClient, "/api/auth/register",
                        "{\"username\":\"race_user\",\"password\":\"secret123\"}"),
                () -> post(setupClient, "/api/auth/setup", "{\"password\":\"secret123\"}"));

        assertThat(results.get(0).status()).isEqualTo(200);
        assertThat(results.get(1).status()).isIn(200, 400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id > 0 AND role = 'ADMIN'", Integer.class))
                .isEqualTo(1);
        int realUsers = jdbc.queryForObject("SELECT count(*) FROM users WHERE id > 0", Integer.class);
        if (results.get(1).status() == 400) {
            assertThat(realUsers).isEqualTo(1);
            assertThat(results.get(1).body().at("/errCode").asText()).isEqualTo("AUTH-TSP-002");
            assertThat(((CookieManager) setupClient.cookieHandler().orElseThrow()).getCookieStore().getCookies())
                    .isEmpty();
        } else {
            assertThat(realUsers).isEqualTo(2);
            assertThat(get(setupClient, "/api/auth/status").body().get("authenticated").asBoolean())
                    .isTrue();
        }
    }

    @Test
    void concurrentFirstSetupIsAtomicAndSessionStartsAfterCommit() throws Exception {
        HttpClient first = client();
        HttpClient second = client();
        List<Resp> results = runTogether(
                () -> post(first, "/api/auth/setup", "{\"password\":\"secret123\"}"),
                () -> post(second, "/api/auth/setup", "{\"password\":\"secret123\"}"));

        assertThat(results).extracting(Resp::status).containsExactlyInAnyOrder(200, 400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id > 0", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id > 0 AND role = 'ADMIN'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'USER_REGISTER'", Integer.class)).isEqualTo(1);

        HttpClient successfulClient = results.get(0).status() == 200 ? first : second;
        Resp status = get(successfulClient, "/api/auth/status");
        assertThat(status.status()).isEqualTo(200);
        assertThat(status.body().get("authenticated").asBoolean()).isTrue();
    }

    private HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    private Resp post(HttpClient client, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return send(client, request);
    }

    private Resp get(HttpClient client, String path) throws Exception {
        return send(client, HttpRequest.newBuilder(uri(path)).GET().build());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private Resp send(HttpClient client, HttpRequest request) throws Exception {
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return new Resp(response.statusCode(), response.body().isBlank() ? JSON.nullNode() : JSON.readTree(response.body()));
    }

    private static List<Resp> runTogether(ThrowingSupplier<Resp> first, ThrowingSupplier<Resp> second)
            throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Resp> a = executor.submit(() -> {
                ready.countDown();
                start.await();
                return first.get();
            });
            Future<Resp> b = executor.submit(() -> {
                ready.countDown();
                start.await();
                return second.get();
            });
            ready.await();
            start.countDown();
            return List.of(a.get(), b.get());
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    private record Resp(int status, JsonNode body) { }
}
