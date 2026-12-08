package com.kasakollective.sqlmcp;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Signed HTTP client for the SQL Accounting REST API (https://api.sql.my).
 *
 * Implements the three GET shapes documented on the wiki:
 *   1. list:   GET /{resource}?offset=0&amp;field=value   (header records only, max 50 per page)
 *   2. detail: GET /{resource}/*?docno=...&amp;code=...    (master + detail lines; indexed fields only)
 *   3. by key: GET /{resource}/{dockey}                   (master + detail lines)
 * plus POST (create), PUT /{dockey} (update) and DELETE /{dockey} for callers
 * that explicitly enable writes.
 *
 * Requests are sent sequentially by the MCP stdio transport, which naturally
 * stays well under the API's 50 requests/second limit. No virtual threads are
 * used on this path: one in-flight tool call at a time is the correct behaviour
 * for a single-user stdio server.
 */
public final class SqlAccountClient {

    /** Fields the detail GET (/*) form accepts as filters, per the wiki FAQ. */
    public static final Set<String> DETAIL_FILTER_FIELDS =
            Set.of("code", "docdate", "docno", "postdate", "eiv_utc");

    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private static final Pattern DOCKEY = Pattern.compile("[A-Za-z0-9._~-]+");

    private final SqlAccountConfig config;
    private final HttpClient httpClient;

    public SqlAccountClient(SqlAccountConfig config) {
        this.config = config;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.timeout())
                .build();
    }

    public SqlAccountConfig config() {
        return config;
    }

    // ------------------------------------------------------------------ reads

    public String listRecords(ResourceType resource, Map<String, String> filters, int offset) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0");
        }
        URI uri = buildListUri(config.baseUrl(), resource, filters, offset);
        return send("GET", uri, null);
    }

    public String getRecordDetail(ResourceType resource, Map<String, String> indexedFilters) {
        URI uri = buildDetailUri(config.baseUrl(), resource, indexedFilters);
        return send("GET", uri, null);
    }

    public String getRecordByDockey(ResourceType resource, String dockey) {
        URI uri = buildByDockeyUri(config.baseUrl(), resource, dockey);
        return send("GET", uri, null);
    }

    // ----------------------------------------------------------------- writes

    public String createRecord(ResourceType resource, String jsonPayload) {
        requireJsonObject(jsonPayload);
        URI uri = URI.create(config.baseUrl() + "/" + resource.path());
        return send("POST", uri, jsonPayload);
    }

    public String updateRecordByDockey(ResourceType resource, String dockey, String jsonPayload) {
        requireJsonObject(jsonPayload);
        URI uri = buildByDockeyUri(config.baseUrl(), resource, dockey);
        return send("PUT", uri, jsonPayload);
    }

    public String deleteRecordByDockey(ResourceType resource, String dockey) {
        URI uri = buildByDockeyUri(config.baseUrl(), resource, dockey);
        return send("DELETE", uri, null);
    }

    // ------------------------------------------------------------ URL builders

    static URI buildListUri(String baseUrl, ResourceType resource, Map<String, String> filters, int offset) {
        StringBuilder query = new StringBuilder("offset=").append(offset);
        for (Map.Entry<String, String> filter : validateFilters(filters, null).entrySet()) {
            query.append('&').append(encodeQueryComponent(filter.getKey()))
                    .append('=').append(encodeQueryComponent(filter.getValue()));
        }
        return URI.create(baseUrl + "/" + resource.path() + "?" + query);
    }

    static URI buildDetailUri(String baseUrl, ResourceType resource, Map<String, String> indexedFilters) {
        Map<String, String> filters = validateFilters(indexedFilters, DETAIL_FILTER_FIELDS);
        if (filters.isEmpty()) {
            throw new IllegalArgumentException(
                    "At least one detail filter is required (one of: code, docdate, docno, postdate, eiv_utc)");
        }
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> filter : filters.entrySet()) {
            if (query.length() > 0) {
                query.append('&');
            }
            query.append(encodeQueryComponent(filter.getKey()))
                    .append('=').append(encodeQueryComponent(filter.getValue()));
        }
        return URI.create(baseUrl + "/" + resource.path() + "/*?" + query);
    }

    static URI buildByDockeyUri(String baseUrl, ResourceType resource, String dockey) {
        if (dockey == null || !DOCKEY.matcher(dockey.trim()).matches()) {
            throw new IllegalArgumentException("Invalid dockey '" + dockey
                    + "': expected the numeric document key returned by the API (no spaces or slashes)");
        }
        return URI.create(baseUrl + "/" + resource.path() + "/" + dockey.trim());
    }

    /**
     * Validates filter field names (the allowlist above is the real injection
     * stopper; values may legitimately contain the API's ~ range and * wildcard
     * syntax, so they are passed through after proper percent-encoding).
     */
    static Map<String, String> validateFilters(Map<String, String> filters, Set<String> allowedFields) {
        Map<String, String> validated = new LinkedHashMap<>();
        if (filters == null) {
            return validated;
        }
        for (Map.Entry<String, String> entry : filters.entrySet()) {
            String name = entry.getKey() == null ? "" : entry.getKey().trim();
            String value = entry.getValue();
            if (!FIELD_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid filter field name '" + entry.getKey()
                        + "': field names must match [A-Za-z][A-Za-z0-9_]*");
            }
            if (allowedFields != null && !allowedFields.contains(name.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Field '" + name + "' is not available on the detail GET form. "
                        + "Allowed indexed fields: code, docdate, docno, postdate, eiv_utc");
            }
            if (value != null && !value.isBlank()) {
                validated.put(name, value);
            }
        }
        return validated;
    }

    /**
     * Wire encoding for query components: percent-encodes everything except the
     * RFC 3986 unreserved set plus '*' and '~', because the SQL API uses those
     * two characters as live wildcard/range syntax in filter values
     * (e.g. docdate=2026-01-01~2026-01-31, code=*testing*).
     */
    static String encodeQueryComponent(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~' || c == '*';
            if (unreserved) {
                out.append((char) c);
            } else {
                out.append('%');
                out.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xF, 16)));
                out.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return out.toString();
    }

    private static void requireJsonObject(String payload) {
        if (payload == null || payload.isBlank() || !payload.trim().startsWith("{")) {
            throw new IllegalArgumentException("payload must be a JSON object string (the document body, e.g. starting with {\"docno\": ...})");
        }
    }

    // ------------------------------------------------------------------- send

    private String send(String method, URI uri, String body) {
        config.requireCredentials();
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String contentType = body == null ? null : "application/json";

        SigV4Signer signer = new SigV4Signer(
                config.accessKey(), config.secretKey(), config.region(), config.service(),
                config.hasSessionToken() ? config.sessionToken() : null);
        SigV4Signer.SignedRequest signed = signer.sign(method, uri, contentType, payload, Instant.now());

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(config.timeout())
                .header("Authorization", signed.authorization())
                .header("x-amz-date", signed.headers().get("x-amz-date"));
        if (config.hasSessionToken()) {
            builder.header("x-amz-security-token", config.sessionToken());
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(payload));

        try {
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return response.body() == null ? "" : response.body();
            }
            throw new SqlApiException("SQL Account API HTTP " + status + " on " + method + " "
                    + sanitizeUri(uri) + ": " + truncate(response.body(), 1000));
        } catch (IOException e) {
            throw new SqlApiException("Network error calling SQL Account API (" + method + " "
                    + sanitizeUri(uri) + "): " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SqlApiException("Interrupted while calling SQL Account API", e);
        }
    }

    /** URI for error messages: path + field names only, never filter values that could be sensitive. */
    private static String sanitizeUri(URI uri) {
        return uri.getScheme() + "://" + uri.getAuthority() + uri.getRawPath();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "...[truncated]";
    }

    public static final class SqlApiException extends RuntimeException {
        public SqlApiException(String message) {
            super(message);
        }

        public SqlApiException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
