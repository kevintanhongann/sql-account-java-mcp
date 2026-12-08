package com.kasakollective.sqlmcp;

import java.util.Locale;

/**
 * SQL Accounting REST resources exposed by this MCP server.
 * Path values are the literal, lowercase API Gateway paths documented on
 * https://wiki.sql.com.my/wiki/Restful_API (for example /salesinvoice).
 */
public enum ResourceType {
    CUSTOMER("customer"),
    AGENT("agent"),
    STOCK_ITEM("stockitem"),
    SALES_INVOICE("salesinvoice"),
    PURCHASE_INVOICE("purchaseinvoice"),
    CUSTOMER_PAYMENT("customerpayment"),
    PAYMENT_VOUCHER("paymentvoucher"),
    JOURNAL_ENTRY("journalentry"),
    STOCK_RECEIVED("stockreceived"),
    STOCK_TRANSFER("stocktransfer"),
    STOCK_ADJUSTMENT("stockadjustment");

    private final String path;

    ResourceType(String path) {
        this.path = path;
    }

    public String path() {
        return path;
    }

    /** Accepts the enum name ("SALES_INVOICE"), the API path ("salesinvoice"), or either in any case. */
    public static ResourceType fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("resource is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT)
                .replace("_", "").replace("-", "").replace(" ", "");
        for (ResourceType type : values()) {
            if (type.path.equals(normalized) || type.name().toLowerCase(Locale.ROOT).replace("_", "").equals(normalized)) {
                return type;
            }
        }
        StringBuilder allowed = new StringBuilder();
        for (ResourceType type : values()) {
            if (allowed.length() > 0) {
                allowed.append(", ");
            }
            allowed.append(type.path);
        }
        throw new IllegalArgumentException("Unknown resource '" + raw + "'. Allowed values: " + allowed);
    }
}
