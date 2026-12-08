# SQL Account MCP Server (Java)

An unofficial MCP server that exposes the **SQL Accounting** (eStream, Malaysia)
REST API — https://wiki.sql.com.my/wiki/Restful_API — to MCP clients such as
Hermes, Claude Desktop/Code, Cursor, or MCP Inspector.

- Transport: STDIO (the client launches the jar as a child process)
- Stack: Java 21, official MCP Java SDK 2.1.0 (legacy 2025-11-25 protocol
  revision — the revision mainstream clients speak today), Maven shade jar
- Auth: AWS Signature Version 4 signing implemented in-process
  (`SigV4Signer`), service `execute-api`, region `ap-southeast-1`,
  host `api.sql.my`. Keys stay in environment variables, never in code
  or tool arguments.
- Default safety posture: **read-only**. Write tools are not registered
  unless `SQLACC_ENABLE_WRITES=true`.

This is a community tool, not made or endorsed by eStream MSC.
"SQL Account" / "SQL Accounting" are eStream's trademarks.

## Tools

Read tools (always registered):

| Tool | What it does |
| --- | --- |
| `list_records` | List header/master records for a resource with field filters (`~` ranges, `*` wildcards) and offset pagination. Max 50 records per page; `fetch_all_pages=true` pages automatically (cap 10 pages / 500 records). |
| `get_record_detail` | One record **with detail lines** via the `/*?` GET form. Indexed filters only: `code`, `docno`, `docdate`, `postdate`, `eiv_utc`. |
| `get_record_by_dockey` | One record with detail lines by numeric `dockey`. |

Resources: `customer`, `agent`, `stockitem`, `salesinvoice`,
`purchaseinvoice`, `customerpayment`, `paymentvoucher`, `journalentry`,
`stockreceived`, `stocktransfer`, `stockadjustment`.

Write tools (only when `SQLACC_ENABLE_WRITES=true`):

| Tool | What it does |
| --- | --- |
| `create_record` | POST a full JSON document. Use `docno: "<<New>>"` for auto-assigned numbers. |
| `update_record` | PUT by `dockey`. Fetch the record first and increment `updatecount` by 1 or SQL Accounting rejects it. |
| `delete_record` | DELETE by `dockey`. Destructive — confirm the exact record first. |

## Prerequisites

1. SQL Accounting 5.2025.1038.875 or newer with the REST API service set up
   (the client PC running SQL Accounting must be online; see the wiki —
   E Stream charges a setup fee for the API).
2. A dedicated API user with an access key / secret key:
   in SQL Accounting, Tools > Maintain User, create e.g. `APIUser`,
   then More > API Secret Key > Generate. Give it only the rights it needs.
3. JDK 21+ to build, JDK 17+ runtime to run the jar (built with `--release 21`).

## Configuration (environment variables)

| Variable | Required | Default |
| --- | --- | --- |
| `SQLACC_ACCESS_KEY` | yes, for any API call | — |
| `SQLACC_SECRET_KEY` | yes, for any API call | — |
| `SQLACC_BASE_URL` | no | `https://api.sql.my` |
| `SQLACC_REGION` | no | `ap-southeast-1` |
| `SQLACC_SERVICE` | no | `execute-api` |
| `SQLACC_SESSION_TOKEN` | no (temporary credentials only) | — |
| `SQLACC_TIMEOUT_SECONDS` | no | `20` (clamped 1–120) |
| `SQLACC_ENABLE_WRITES` | no | `false` |

## Build and run

```bash
mvn package
java -jar target/sql-account-mcp.jar
```

The server waits for MCP JSON-RPC on stdin; all logging goes to stderr and
stdout is reserved for protocol messages. With no keys configured the server
still starts and lists tools; tool calls then return a clear error naming the
missing env vars instead of crashing.

## Connect to Hermes

Add to `~/.hermes/config.yaml`, then restart Hermes:

```yaml
mcp_servers:
  sqlaccount:
    command: "java"
    args: ["-jar", "/absolute/path/to/sql-account-java-mcp/target/sql-account-mcp.jar"]
    env:
      SQLACC_ACCESS_KEY: "your access key"
      SQLACC_SECRET_KEY: "your secret key"
      # SQLACC_ENABLE_WRITES: "true"   # only if you really want write tools
```

Tools appear as `mcp_sqlaccount_list_records`, `mcp_sqlaccount_get_record_detail`, etc.

Example prompts once connected:

- "List this month's sales invoices for customer 400-A0001"
- "Show invoice IV-00012 with its item lines"
- "How many stock items are there — check pagination, don't just count the first page"

## Design notes

- **No Spring required.** The plain MCP Java SDK is enough for a stdio tool.
  If you later want a remotely hosted HTTP server, the same
  `SqlAccountClient`/`SigV4Signer` code ports unchanged into a Spring AI 2.0
  `spring-ai-starter-mcp-server-webmvc` (STREAMABLE) app with `@McpTool`
  methods — but note the Spring starters expose an unauthenticated endpoint
  by default, so you must put your own auth in front of it.
- **Sequential by design.** The stdio transport handles one tool call at a
  time (SDK logs show `boundedElastic`), which keeps us far below the API's
  50 requests/second limit. Virtual threads would add nothing here.
- **SigV4** is implemented directly (HMAC-SHA256, JDK crypto only, no AWS SDK
  dependency) and unit-tested against the AWS documentation worked example,
  plus the `/*` detail-path encoding (`%2A` in the canonical URI, literal `*`
  on the wire, matching the wiki's Python/Node/PHP samples).
- **Filter values vs field names:** field names are strictly validated
  (`[A-Za-z][A-Za-z0-9_]*`, plus the indexed-field allowlist for detail GETs);
  values may use the API's documented `~` range and `*` wildcard syntax and
  are percent-encoded for the wire.
- Responses are passed through as raw JSON text. SQL Accounting payload
  shapes vary per document type (header + `sdsdocdetail`-style arrays), so
  modelling every schema in Java would be brittle; the tool descriptions
  tell the model to fetch a detail record to copy a document's structure.

## Tests

```bash
mvn test
```

12 unit tests: AWS SigV4 documentation vector, canonical URI/query encoding,
the three GET URL shapes, field/dockey validation, resource parsing, and
config defaults/write gate. The server was also exercised end-to-end over
stdio JSON-RPC (`initialize` → `tools/list` → `tools/call`): 3 read tools by
default, 6 with writes enabled, clean error results, clean exit on EOF.

Not yet verified: a live call against `api.sql.my` (requires real/demo API
keys — request demo access via support@sql.com.my). The signer and URL
construction are covered by tests, but test against a demo company first.

## Licence

MIT
