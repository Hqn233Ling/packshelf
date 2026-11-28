package com.hqn.packshelf;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * HTTP 调用策略：指数退避重试 + 限流诊断。
 *
 * <p>只对**可恢复**的失败重试：网络异常、5xx、以及 {@code Retry-After} 明确要求等待的响应。
 * 4xx 一律立刻返回，交给调用方解释（404 = 没有这个仓库/引用，403 = 没权限）。
 *
 * <p>限流（429，或 403 且 {@code x-ratelimit-remaining: 0}）**不重试**——重试只会把配额烧得更快，
 * 直接抛 {@link RateLimited}，消息里带「多久后重置」和「配 token」的可执行建议。
 */
final class Http {

    /** 默认最多 3 次尝试；退避 500ms → 1s（+抖动），上限 8s。 */
    record RetryPolicy(int maxAttempts, long baseDelayMs, long maxDelayMs) {

        static RetryPolicy defaults() {
            return new RetryPolicy(3, 500, 8_000);
        }
    }

    /** 配额耗尽：不重试，直接把可执行提示抛给上层。 */
    static final class RateLimited extends IOException {
        RateLimited(String message) {
            super(message);
        }
    }

    private Http() {
    }

    static <T> HttpResponse<T> retrying(HttpClient client, HttpRequest request,
                                        HttpResponse.BodyHandler<T> handler, RetryPolicy policy,
                                        Consumer<String> onRetry) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            HttpResponse<T> response;
            try {
                response = client.send(request, handler);
            } catch (IOException e) {
                last = e;
                if (attempt == policy.maxAttempts()) {
                    break;
                }
                pause(policy, attempt, onRetry, "网络错误：" + e.getMessage(), -1);
                continue;
            }

            int status = response.statusCode();
            if (status == 429 || (status == 403 && quotaExhausted(response))) {
                throw rateLimited(response);
            }
            if (status >= 500 && attempt < policy.maxAttempts()) {
                closeQuietly(response.body());
                pause(policy, attempt, onRetry, "服务端 HTTP " + status, retryAfterMs(response));
                continue;
            }
            return response;
        }
        throw last != null ? last : new IOException("请求失败（已尝试 " + policy.maxAttempts() + " 次）");
    }

    static boolean quotaExhausted(HttpResponse<?> response) {
        return response.headers().firstValue("x-ratelimit-remaining")
                .map("0"::equals)
                .orElse(false);
    }

    static RateLimited rateLimited(HttpResponse<?> response) {
        String remaining = response.headers().firstValue("x-ratelimit-remaining").orElse("?");
        String reset = resetDescription(response);
        return new RateLimited("GitHub API 限流（HTTP " + response.statusCode() + "，剩余配额 " + remaining
                + (reset.isEmpty() ? "" : "，" + reset)
                + "）。匿名调用每小时 60 次；可把只读 token 配到 config.yml 的 remote.token，或稍后重试");
    }

    /** 例如「12 分钟后重置」；拿不到就用空串。 */
    static String resetDescription(HttpResponse<?> response) {
        String raw = response.headers().firstValue("x-ratelimit-reset").orElse(null);
        if (raw == null) {
            return "";
        }
        try {
            long epochSecond = Long.parseLong(raw.trim());
            long seconds = epochSecond - Instant.now().getEpochSecond();
            if (seconds <= 0) {
                return "配额已重置";
            }
            return seconds >= 60 ? (seconds / 60) + " 分钟后重置" : seconds + " 秒后重置";
        } catch (NumberFormatException ignored) {
            return "";
        }
    }

    /** {@code Retry-After}（秒）；没有或解析不了返回 -1。 */
    static long retryAfterMs(HttpResponse<?> response) {
        String raw = response.headers().firstValue("retry-after").orElse(null);
        if (raw == null) {
            return -1;
        }
        try {
            return Math.max(0, Long.parseLong(raw.trim())) * 1000L;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static void pause(RetryPolicy policy, int attempt, Consumer<String> onRetry,
                              String reason, long explicitWaitMs) throws InterruptedException {
        long wait = explicitWaitMs >= 0
                ? Math.min(explicitWaitMs, policy.maxDelayMs())
                : Math.min(policy.maxDelayMs(), policy.baseDelayMs() << (attempt - 1));
        // 抖动：避免多个包同时抓取时对齐重试
        wait += ThreadLocalRandom.current().nextLong(Math.max(1, wait / 3 + 1));
        if (onRetry != null) {
            onRetry.accept(reason + "；第 " + attempt + " 次重试，约 " + wait + "ms 后");
        }
        Thread.sleep(wait);
    }

    private static void closeQuietly(Object body) {
        if (body instanceof InputStream in) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 丢弃重试响应体
            }
        }
    }
}
