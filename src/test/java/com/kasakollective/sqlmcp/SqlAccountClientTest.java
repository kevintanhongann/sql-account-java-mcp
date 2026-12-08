package com.kasakollective.sqlmcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class SqlAccountClientTest {

    private static Map<String, String> filters(String... keyValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put(keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    @Test
    void listUriHasOffsetFirstThenFilters() {
        URI uri = SqlAccountClient.buildListUri(
                "https://api.sql.my", ResourceType.SALES_INVOICE,
                filters("docdate", "2026-01-01~2026-01-31"), 50);
        assertEquals("https://api.sql.my/salesinvoice?offset=50&docdate=2026-01-01~2026-01-31", uri.toString());
    }

    @Test
    void detailUriUsesStarPathSegment() {
        URI uri = SqlAccountClient.buildDetailUri(
                "https://api.sql.my", ResourceType.PURCHASE_INVOICE,
                filters("docno", "PI-00001", "code", "400-A0001"));
        assertEquals("https://api.sql.my/purchaseinvoice/*?docno=PI-00001&code=400-A0001", uri.toString());
    }

    @Test
    void detailUriRejectsNonIndexedFields() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                SqlAccountClient.buildDetailUri("https://api.sql.my", ResourceType.SALES_INVOICE,
                        filters("amount", "100")));
        assertTrue(ex.getMessage().contains("not available on the detail GET"), ex.getMessage());
    }

    @Test
    void detailUriRejectsEmptyFilters() {
        assertThrows(IllegalArgumentException.class, () ->
                SqlAccountClient.buildDetailUri("https://api.sql.my", ResourceType.SALES_INVOICE, Map.of()));
    }

    @Test
    void byDockeyUriAndValidation() {
        assertEquals("https://api.sql.my/journalentry/5476",
                SqlAccountClient.buildByDockeyUri(
                        "https://api.sql.my", ResourceType.JOURNAL_ENTRY, "5476").toString());
        assertThrows(IllegalArgumentException.class, () ->
                SqlAccountClient.buildByDockeyUri("https://api.sql.my", ResourceType.CUSTOMER, "../salesinvoice"));
        assertThrows(IllegalArgumentException.class, () ->
                SqlAccountClient.buildByDockeyUri("https://api.sql.my", ResourceType.CUSTOMER, "a b"));
    }

    @Test
    void invalidFilterFieldNameIsRejected() {
        assertThrows(IllegalArgumentException.class, () ->
                SqlAccountClient.buildListUri("https://api.sql.my", ResourceType.CUSTOMER,
                        filters("code; DROP TABLE", "x"), 0));
    }

    @Test
    void resourceNamesResolveByNameOrPath() {
        assertEquals(ResourceType.SALES_INVOICE, ResourceType.fromString("salesinvoice"));
        assertEquals(ResourceType.SALES_INVOICE, ResourceType.fromString("SALES_INVOICE"));
        assertEquals(ResourceType.JOURNAL_ENTRY, ResourceType.fromString("JournalEntry"));
        assertEquals(ResourceType.CUSTOMER_PAYMENT, ResourceType.fromString("customerpayment"));
        assertThrows(IllegalArgumentException.class, () -> ResourceType.fromString("nosuchthing"));
    }

    @Test
    void configDefaultsAndWriteGate() {
        SqlAccountConfig config = SqlAccountConfig.fromEnv(name -> switch (name) {
            case "SQLACC_ACCESS_KEY" -> " AKTEST ";
            case "SQLACC_SECRET_KEY" -> "SKTEST";
            default -> null;
        });
        assertEquals("https://api.sql.my", config.baseUrl());
        assertEquals("AKTEST", config.accessKey());
        assertEquals("ap-southeast-1", config.region());
        assertEquals("execute-api", config.service());
        assertEquals(20, config.timeout().toSeconds());
        assertEquals(false, config.writesEnabled());

        SqlAccountConfig writesOn = SqlAccountConfig.fromEnv(name -> switch (name) {
            case "SQLACC_ENABLE_WRITES" -> "true";
            case "SQLACC_TIMEOUT_SECONDS" -> "9999";
            default -> null;
        });
        assertTrue(writesOn.writesEnabled());
        assertEquals(120, writesOn.timeout().toSeconds());
        assertThrows(IllegalStateException.class, writesOn::requireCredentials);
    }
}
