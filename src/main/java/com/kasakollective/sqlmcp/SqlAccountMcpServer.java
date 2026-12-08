package com.kasakollective.sqlmcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP server (STDIO transport) exposing the SQL Accounting REST API as tools.
 *
 * Read tools are always registered. Write tools (create/update/delete) are
 * registered only when SQLACC_ENABLE_WRITES=true, so a default deployment
 * physically cannot mutate the accounting system.
 *
 * stdout is reserved for MCP JSON-RPC: all logging goes to stderr
 * (slf4j-simple), and credentials live only in environment variables.
 */
public final class SqlAccountMcpServer {

    private static final Logger logger = LoggerFactory.getLogger(SqlAccountMcpServer.class);
    private static final McpJsonMapper JSON = McpJsonDefaults.getMapper();
    private static final TypeRef<Map<String, Object>> MAP_TYPE = new TypeRef<>() {
    };

    /** SQL API page size: GET returns at most 50 records per page. */
    private static final int PAGE_SIZE = 50;
    private static final int MAX_FETCH_ALL_PAGES = 10;

    private static final String RESOURCE_PROPERTY =
            "\"resource\": {\"type\": \"string\", \"description\": \"SQL Accounting resource. One of: "
                    + "customer, agent, stockitem, salesinvoice, purchaseinvoice, customerpayment, "
                    + "paymentvoucher, journalentry, stockreceived, stocktransfer, stockadjustment\"}";

    private static final String FILTERS_PROPERTY =
            "\"filters\": {\"type\": \"object\", \"additionalProperties\": {\"type\": \"string\"}, "
                    + "\"description\": \"Optional field filters by SQL field name, e.g. "
                    + "{\\\"docno\\\": \\\"IV-00012\\\"} or {\\\"docdate\\\": \\\"2026-01-01~2026-01-31\\\"} "
                    + "or {\\\"code\\\": \\\"*testing*\\\"}. Values support ~ for ranges "
                    + "(dates YYYY-MM-DD, also numeric/string ranges) and * for wildcards\"}";

    private static final String LIST_SCHEMA = """
            {
              "type": "object",
              "properties": {
                %s,
                %s,
                "offset": {"type": "integer", "minimum": 0, "description": "Page offset, default 0. The API returns at most 50 records per page: use offset 0, 50, 100, ... and check the pagination object in the response before totalling anything"},
                "fetch_all_pages": {"type": "boolean", "description": "If true, automatically fetch following pages (50 records each) up to 10 pages / 500 records and return a JSON array of page objects"}
              },
              "required": ["resource"]
            }
            """.formatted(RESOURCE_PROPERTY, FILTERS_PROPERTY);

    private static final String DETAIL_SCHEMA = """
            {
              "type": "object",
              "properties": {
                %s,
                "filters": {"type": "object", "additionalProperties": {"type": "string"}, "description": "Indexed detail filters only, at least one required: code, docno, docdate, postdate, or eiv_utc. Example: {\\"docno\\": \\"IV-00012\\", \\"code\\": \\"400-A0001\\"}"}
              },
              "required": ["resource", "filters"]
            }
            """.formatted(RESOURCE_PROPERTY);

    private static final String BY_DOCKEY_SCHEMA = """
            {
              "type": "object",
              "properties": {
                %s,
                "dockey": {"type": "string", "description": "Numeric document key (dockey field) from a list or detail response"}
              },
              "required": ["resource", "dockey"]
            }
            """.formatted(RESOURCE_PROPERTY);

    private static final String CREATE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                %s,
                "payload": {"type": "string", "description": "JSON object string with the full document body, e.g. copy the structure of a get_record_detail response. Set docno to <<New>> to let SQL Accounting auto-assign the document number"}
              },
              "required": ["resource", "payload"]
            }
            """.formatted(RESOURCE_PROPERTY);

    private static final String UPDATE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                %s,
                "dockey": {"type": "string", "description": "Numeric document key of the record to update"},
                "payload": {"type": "string", "description": "JSON object string with the full updated document. IMPORTANT: fetch the record first and increment its updatecount field by 1, otherwise SQL Accounting rejects the update with 'Record has been changed by other users'"}
              },
              "required": ["resource", "dockey", "payload"]
            }
            """.formatted(RESOURCE_PROPERTY);

    private static final String DELETE_SCHEMA = BY_DOCKEY_SCHEMA;

    private static final Tool LIST_TOOL = Tool.builder("list_records", JSON, LIST_SCHEMA)
            .description("List SQL Accounting records (header/master data only, no detail lines) for a resource, "
                    + "with optional field filters and offset pagination (max 50 records per page). "
                    + "Use get_record_detail when detail lines are needed. Always check the pagination "
                    + "object before treating a partial page as a complete result set.")
            .build();

    private static final Tool DETAIL_TOOL = Tool.builder("get_record_detail", JSON, DETAIL_SCHEMA)
            .description("Get a single SQL Accounting record including its detail lines, using the detail "
                    + "GET form filtered by indexed fields only (code, docno, docdate, postdate, eiv_utc). "
                    + "Use this to inspect an invoice with its lines, or to copy the full JSON structure "
                    + "before creating or updating a document.")
            .build();

    private static final Tool BY_DOCKEY_TOOL = Tool.builder("get_record_by_dockey", JSON, BY_DOCKEY_SCHEMA)
            .description("Get a single SQL Accounting record including detail lines, directly by its numeric "
                    + "dockey document key.")
            .build();

    private static final Tool CREATE_TOOL = Tool.builder("create_record", JSON, CREATE_SCHEMA)
            .description("Create a new SQL Accounting document (POST). Only registered when "
                    + "SQLACC_ENABLE_WRITES=true. The payload must be a full JSON document; "
                    + "use docno <<New>> for auto-assigned numbers.")
            .build();

    private static final Tool UPDATE_TOOL = Tool.builder("update_record", JSON, UPDATE_SCHEMA)
            .description("Update an existing SQL Accounting document by dockey (PUT). Only registered when "
                    + "SQLACC_ENABLE_WRITES=true. Fetch the record first and increment updatecount by 1 "
                    + "in the payload, otherwise the update is rejected.")
            .build();

    private static final Tool DELETE_TOOL = Tool.builder("delete_record", JSON, DELETE_SCHEMA)
            .description("Delete a SQL Accounting record by dockey (DELETE). Only registered when "
                    + "SQLACC_ENABLE_WRITES=true. This is destructive: confirm the exact record with the "
                    + "user before calling.")
            .build();

    private SqlAccountMcpServer() {
    }

    public static void main(String[] args) {
        SqlAccountConfig config = SqlAccountConfig.fromEnv();
        SqlAccountClient client = new SqlAccountClient(config);

        // Stdout carries the protocol. Everything the server logs goes to stderr.
        var builder = McpServer.sync(new StdioServerTransportProvider(JSON))
                .serverInfo("sql-account", "0.1.0")
                .capabilities(ServerCapabilities.builder().tools(false).build())
                .toolCall(LIST_TOOL, (exchange, request) -> listRecords(client, request))
                .toolCall(DETAIL_TOOL, (exchange, request) -> getRecordDetail(client, request))
                .toolCall(BY_DOCKEY_TOOL, (exchange, request) -> getRecordByDockey(client, request));

        if (config.writesEnabled()) {
            logger.warn("SQLACC_ENABLE_WRITES=true: create/update/delete tools are REGISTERED. "
                    + "This server can mutate the connected SQL Accounting company file.");
            builder.toolCall(CREATE_TOOL, (exchange, request) -> createRecord(client, request))
                    .toolCall(UPDATE_TOOL, (exchange, request) -> updateRecord(client, request))
                    .toolCall(DELETE_TOOL, (exchange, request) -> deleteRecord(client, request));
        }

        logger.info("sql-account MCP server starting (baseUrl={}, writesEnabled={})",
                config.baseUrl(), config.writesEnabled());
        builder.build();
    }

    // ------------------------------------------------------------- tool logic

    private static CallToolResult listRecords(SqlAccountClient client, CallToolRequest request) {
        try {
            ResourceType resource = ResourceType.fromString(asString(request, "resource"));
            Map<String, String> filters = asStringMap(request, "filters");
            int offset = asInt(request, "offset", 0);
            boolean fetchAll = asBoolean(request, "fetch_all_pages", false);

            if (!fetchAll) {
                return text(client.listRecords(resource, filters, offset));
            }
            StringBuilder pages = new StringBuilder("[");
            for (int page = 0; page < MAX_FETCH_ALL_PAGES; page++) {
                String body = client.listRecords(resource, filters, offset + page * PAGE_SIZE);
                if (page > 0) {
                    pages.append(',');
                }
                pages.append(body == null || body.isBlank() ? "{}" : body);
                if (pageRowCount(body) < PAGE_SIZE) {
                    break;
                }
            }
            return text(pages.append(']').toString());
        } catch (Exception e) {
            return error(e);
        }
    }

    private static CallToolResult getRecordDetail(SqlAccountClient client, CallToolRequest request) {
        try {
            ResourceType resource = ResourceType.fromString(asString(request, "resource"));
            Map<String, String> filters = asStringMap(request, "filters");
            return text(client.getRecordDetail(resource, filters));
        } catch (Exception e) {
            return error(e);
        }
    }

    private static CallToolResult getRecordByDockey(SqlAccountClient client, CallToolRequest request) {
        try {
            ResourceType resource = ResourceType.fromString(asString(request, "resource"));
            return text(client.getRecordByDockey(resource, asString(request, "dockey")));
        } catch (Exception e) {
            return error(e);
        }
    }

    private static CallToolResult createRecord(SqlAccountClient client, CallToolRequest request) {
        try {
            ResourceType resource = ResourceType.fromString(asString(request, "resource"));
            return text(client.createRecord(resource, asString(request, "payload")));
        } catch (Exception e) {
            return error(e);
        }
    }

    private static CallToolResult updateRecord(SqlAccountClient client, CallToolRequest request) {
        try {
            ResourceType resource = ResourceType.fromString(asString(request, "resource"));
            return text(client.updateRecordByDockey(
                    resource, asString(request, "dockey"), asString(request, "payload")));
        } catch (Exception e) {
            return error(e);
        }
    }

    private static CallToolResult deleteRecord(SqlAccountClient client, CallToolRequest request) {
        try {
            ResourceType resource = ResourceType.fromString(asString(request, "resource"));
            return text(client.deleteRecordByDockey(resource, asString(request, "dockey")));
        } catch (Exception e) {
            return error(e);
        }
    }

    /** Number of data rows in a list response body, or -1 if the shape is not recognised. */
    private static int pageRowCount(String body) {
        if (body == null || body.isBlank()) {
            return 0;
        }
        try {
            Object data = JSON.readValue(body, MAP_TYPE).get("data");
            if (data instanceof List<?> rows) {
                return rows.size();
            }
            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // ---------------------------------------------------------- arg conversion

    private static Map<String, Object> arguments(CallToolRequest request) {
        return request.arguments() == null ? Map.of() : request.arguments();
    }

    private static String asString(CallToolRequest request, String name) {
        Object value = arguments(request).get(name);
        if (value == null) {
            throw new IllegalArgumentException("Missing required argument '" + name + "'");
        }
        return String.valueOf(value);
    }

    private static int asInt(CallToolRequest request, String name, int fallback) {
        Object value = arguments(request).get(name);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        return Integer.parseInt(String.valueOf(value).trim());
    }

    private static boolean asBoolean(CallToolRequest request, String name, boolean fallback) {
        Object value = arguments(request).get(name);
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        return Boolean.parseBoolean(String.valueOf(value).trim());
    }

    private static Map<String, String> asStringMap(CallToolRequest request, String name) {
        Object value = arguments(request).get(name);
        Map<String, String> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    result.put(String.valueOf(entry.getKey()).trim(), String.valueOf(entry.getValue()));
                }
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ result

    private static CallToolResult text(String body) {
        String safeBody = (body == null || body.isBlank()) ? "{}" : body;
        return CallToolResult.builder()
                .content(List.of(TextContent.builder(safeBody).build()))
                .build();
    }

    private static CallToolResult error(Exception e) {
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        logger.warn("Tool call failed: {}", message);
        return CallToolResult.builder()
                .content(List.of(TextContent.builder("Error: " + message).build()))
                .isError(true)
                .build();
    }
}
