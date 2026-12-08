package com.kasakollective.sqlmcp;

import java.time.Duration;
import java.util.function.Function;

/**
 * Runtime configuration, read from environment variables so credentials
 * never appear in MCP tool arguments, source code, or chat transcripts.
 *
 * SQLACC_ACCESS_KEY    required for any API call
 * SQLACC_SECRET_KEY    required for any API call
 * SQLACC_BASE_URL      default https://api.sql.my
 * SQLACC_REGION        default ap-southeast-1
 * SQLACC_SERVICE       default execute-api
 * SQLACC_SESSION_TOKEN optional, only for temporary credentials
 * SQLACC_TIMEOUT_SECONDS default 20, clamped to 1..120
 * SQLACC_ENABLE_WRITES default false; write tools are not even registered unless true
 */
public record SqlAccountConfig(
        String baseUrl,
        String accessKey,
        String secretKey,
        String region,
        String service,
        String sessionToken,
        Duration timeout,
        boolean writesEnabled) {

    public static SqlAccountConfig fromEnv() {
        return fromEnv(System::getenv);
    }

    static SqlAccountConfig fromEnv(Function<String, String> env) {
        String baseUrl = valueOrDefault(env.apply("SQLACC_BASE_URL"), "https://api.sql.my");
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        long timeoutSeconds = 20L;
        String timeoutRaw = env.apply("SQLACC_TIMEOUT_SECONDS");
        if (timeoutRaw != null && !timeoutRaw.isBlank()) {
            try {
                timeoutSeconds = Long.parseLong(timeoutRaw.trim());
            } catch (NumberFormatException ignored) {
                timeoutSeconds = 20L;
            }
        }
        timeoutSeconds = Math.max(1L, Math.min(120L, timeoutSeconds));
        return new SqlAccountConfig(
                baseUrl,
                trimToEmpty(env.apply("SQLACC_ACCESS_KEY")),
                trimToEmpty(env.apply("SQLACC_SECRET_KEY")),
                valueOrDefault(env.apply("SQLACC_REGION"), "ap-southeast-1"),
                valueOrDefault(env.apply("SQLACC_SERVICE"), "execute-api"),
                trimToEmpty(env.apply("SQLACC_SESSION_TOKEN")),
                Duration.ofSeconds(timeoutSeconds),
                Boolean.parseBoolean(valueOrDefault(env.apply("SQLACC_ENABLE_WRITES"), "false")));
    }

    /**
     * Validated lazily at call time (not at startup) so the server can still
     * start and list its tools when no credentials are configured yet.
     */
    public void requireCredentials() {
        if (accessKey.isBlank() || secretKey.isBlank()) {
            throw new IllegalStateException(
                    "Missing SQLACC_ACCESS_KEY and/or SQLACC_SECRET_KEY environment variables. "
                            + "Create a dedicated API user in SQL Accounting (Tools > Maintain User > "
                            + "More > API Secret Key) and pass the keys via the MCP server env config, "
                            + "never as tool arguments.");
        }
    }

    public boolean hasSessionToken() {
        return sessionToken != null && !sessionToken.isBlank();
    }

    private static String valueOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
