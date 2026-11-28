package com.hqn.packshelf;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 重试策略：本地 {@link HttpServer} 模拟 5xx / 429 / 403，验证「该重试的才重试」。
 * 退避用毫秒级策略，测试很快。
 */
class HttpTest {

    private static final Http.RetryPolicy FAST = new Http.RetryPolicy(3, 1, 5);

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();
    private final Map<String, String> headers = new ConcurrentHashMap<>();
    private int[] statuses = {200};
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int index = Math.min(hits.getAndIncrement(), statuses.length - 1);
            int status = statuses[index];
            headers.forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            byte[] body = ("status=" + status).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private HttpRequest request() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/x"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
    }

    private HttpResponse<String> call(List<String> notes) throws Exception {
        return Http.retrying(client, request(), HttpResponse.BodyHandlers.ofString(), FAST, notes::add);
    }

    @Test
    void retriesServerErrorThenSucceeds() throws Exception {
        statuses = new int[]{503, 502, 200};
        List<String> notes = new ArrayList<>();

        HttpResponse<String> response = call(notes);

        assertEquals(200, response.statusCode());
        assertEquals(3, hits.get());
        assertEquals(2, notes.size(), notes.toString());
        assertTrue(notes.get(0).contains("503"), notes.toString());
    }

    @Test
    void lastAttemptIsReturnedEvenIfStillFailing() throws Exception {
        statuses = new int[]{500};
        List<String> notes = new ArrayList<>();

        HttpResponse<String> response = call(notes);

        assertEquals(500, response.statusCode(), "重试用尽后把最后一次响应交给上层解释");
        assertEquals(3, hits.get());
        assertEquals(2, notes.size(), "只应重试 2 次，第 3 次不再等待");
    }

    @Test
    void doesNotRetryClientErrors() throws Exception {
        statuses = new int[]{404};
        List<String> notes = new ArrayList<>();

        assertEquals(404, call(notes).statusCode());
        assertEquals(1, hits.get(), "404 不该重试");
        assertTrue(notes.isEmpty());
    }

    @Test
    void rateLimitIsNotRetriedAndSaysHowToFix() {
        statuses = new int[]{403};
        headers.put("x-ratelimit-remaining", "0");
        headers.put("x-ratelimit-reset", String.valueOf(System.currentTimeMillis() / 1000 + 600));

        Http.RateLimited e = assertThrows(Http.RateLimited.class, () -> call(new ArrayList<>()));

        assertTrue(e.getMessage().contains("限流"), e.getMessage());
        assertTrue(e.getMessage().contains("token"), e.getMessage());
        assertTrue(e.getMessage().contains("重置"), e.getMessage());
        assertEquals(1, hits.get(), "限流不该重试");
    }

    @Test
    void tooManyRequestsIsRateLimited() {
        statuses = new int[]{429};
        assertThrows(Http.RateLimited.class, () -> call(new ArrayList<>()));
        assertEquals(1, hits.get());
    }

    @Test
    void forbiddenWithoutQuotaSignalIsReturned() throws Exception {
        statuses = new int[]{403};
        headers.put("x-ratelimit-remaining", "17");

        assertEquals(403, call(new ArrayList<>()).statusCode());
        assertEquals(1, hits.get(), "403 但不是配额问题 → 交给上层解释");
    }

    @Test
    void retryAfterHeaderIsRead() throws Exception {
        statuses = new int[]{503, 200};
        headers.put("retry-after", "0");

        assertEquals(200, call(new ArrayList<>()).statusCode());
        assertEquals(2, hits.get());
    }

    @Test
    void networkFailureIsRetriedThenReported() throws Exception {
        int port = server.getAddress().getPort();
        server.stop(0);
        HttpRequest dead = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/x"))
                .timeout(Duration.ofMillis(800))
                .GET()
                .build();
        List<String> notes = new ArrayList<>();

        assertThrows(IOException.class, () ->
                Http.retrying(client, dead, HttpResponse.BodyHandlers.ofString(), FAST, notes::add));
        assertEquals(2, notes.size(), "3 次尝试 → 2 次重试提示：" + notes);
        assertTrue(notes.get(0).contains("网络错误"), notes.toString());
    }

    @Test
    void resetDescriptionHandlesMissingHeader() {
        statuses = new int[]{200};
        // 直接验证纯函数：不带 x-ratelimit-reset 时返回空串
        HttpResponse<String> noHeader = new HttpResponse<>() {
            @Override
            public int statusCode() {
                return 403;
            }

            @Override
            public HttpRequest request() {
                return null;
            }

            @Override
            public java.util.Optional<HttpResponse<String>> previousResponse() {
                return java.util.Optional.empty();
            }

            @Override
            public java.net.http.HttpHeaders headers() {
                return java.net.http.HttpHeaders.of(Map.of(), (a, b) -> true);
            }

            @Override
            public String body() {
                return "";
            }

            @Override
            public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
                return java.util.Optional.empty();
            }

            @Override
            public URI uri() {
                return URI.create("https://api.github.com");
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
        assertEquals("", Http.resetDescription(noHeader));
    }
}
