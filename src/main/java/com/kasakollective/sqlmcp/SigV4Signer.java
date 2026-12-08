package com.kasakollective.sqlmcp;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Minimal AWS Signature Version 4 signer (no AWS SDK dependency).
 *
 * SQL Accounting's REST API at api.sql.my is an API Gateway (execute-api)
 * endpoint in ap-southeast-1 that requires SigV4-signed requests, exactly
 * like the Python (botocore), Node (aws4) and PHP (SignatureV4) examples
 * on the wiki. The signing rules implemented here follow:
 * https://docs.aws.amazon.com/IAM/latest/UserGuide/create-signed-request.html
 */
public final class SigV4Signer {

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final String accessKey;
    private final String secretKey;
    private final String region;
    private final String service;
    private final String sessionToken;

    public SigV4Signer(String accessKey, String secretKey, String region, String service, String sessionToken) {
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.region = region;
        this.service = service;
        this.sessionToken = (sessionToken == null || sessionToken.isBlank()) ? null : sessionToken;
    }

    public record SignedRequest(Map<String, String> headers, String authorization) {
    }

    /**
     * @param contentType Content-Type to sign and send, or null for a body-less request
     *                    (the AWS documentation example signs it even on GET, so tests may pass it)
     * @param payload     raw request body bytes (empty array for GET/DELETE)
     */
    public SignedRequest sign(String method, URI uri, String contentType, byte[] payload, Instant now) {
        String amzDate = AMZ_DATE.format(now);
        String dateStamp = DATE_STAMP.format(now);
        String payloadHash = sha256Hex(payload == null ? new byte[0] : payload);

        Map<String, String> canonicalHeaders = new TreeMap<>();
        if (contentType != null && !contentType.isBlank()) {
            canonicalHeaders.put("content-type", contentType.trim());
        }
        canonicalHeaders.put("host", uri.getAuthority().toLowerCase(Locale.ROOT));
        canonicalHeaders.put("x-amz-date", amzDate);
        if (sessionToken != null) {
            canonicalHeaders.put("x-amz-security-token", sessionToken);
        }

        StringBuilder headerBlock = new StringBuilder();
        for (Map.Entry<String, String> entry : canonicalHeaders.entrySet()) {
            headerBlock.append(entry.getKey()).append(':').append(entry.getValue().trim()).append('\n');
        }
        String signedHeaders = String.join(";", canonicalHeaders.keySet());

        String canonicalRequest = String.join("\n",
                method.toUpperCase(Locale.ROOT),
                canonicalUri(uri),
                canonicalQuery(uri),
                headerBlock.toString(),
                signedHeaders,
                payloadHash);

        String scope = dateStamp + "/" + region + "/" + service + "/aws4_request";
        String stringToSign = String.join("\n",
                "AWS4-HMAC-SHA256",
                amzDate,
                scope,
                sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8)));

        byte[] signingKey = deriveSigningKey(dateStamp);
        String signature = HexFormat.of().formatHex(
                hmacSha256(signingKey, stringToSign.getBytes(StandardCharsets.UTF_8)));

        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("x-amz-date", amzDate);
        if (sessionToken != null) {
            headers.put("x-amz-security-token", sessionToken);
        }
        return new SignedRequest(headers, authorization);
    }

    private byte[] deriveSigningKey(String dateStamp) {
        byte[] kDate = hmacSha256(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8),
                dateStamp.getBytes(StandardCharsets.UTF_8));
        byte[] kRegion = hmacSha256(kDate, region.getBytes(StandardCharsets.UTF_8));
        byte[] kService = hmacSha256(kRegion, service.getBytes(StandardCharsets.UTF_8));
        return hmacSha256(kService, "aws4_request".getBytes(StandardCharsets.UTF_8));
    }

    /** Encodes every non-unreserved byte as %XX (RFC 3986), as SigV4 canonicalisation requires. */
    static String encodeRfc3986(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~';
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

    static String canonicalUri(URI uri) {
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        // Raw path segments are already percent-encoded on the wire; decode then
        // re-encode strictly, except that '/' separators stay literal.
        StringBuilder out = new StringBuilder();
        String[] segments = rawPath.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                out.append('/');
            }
            out.append(encodeRfc3986(percentDecode(segments[i])));
        }
        return out.toString();
    }

    private static String canonicalQuery(URI uri) {
        String rawQuery = uri.getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String pair : rawQuery.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            pairs.add(new String[]{encodeRfc3986(percentDecode(name)), encodeRfc3986(percentDecode(value))});
        }
        pairs.sort((a, b) -> {
            int byName = a[0].compareTo(b[0]);
            return byName != 0 ? byName : a[1].compareTo(b[1]);
        });
        StringBuilder out = new StringBuilder();
        for (String[] pair : pairs) {
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(pair[0]).append('=').append(pair[1]);
        }
        return out.toString();
    }

    static String percentDecode(String value) {
        StringBuilder out = new StringBuilder();
        byte[] buffer = new byte[value.length()];
        int buffered = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    buffer[buffered++] = (byte) ((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            if (buffered > 0) {
                out.append(new String(buffer, 0, buffered, StandardCharsets.UTF_8));
                buffered = 0;
            }
            out.append(c);
        }
        if (buffered > 0) {
            out.append(new String(buffer, 0, buffered, StandardCharsets.UTF_8));
        }
        return out.toString();
    }

    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
