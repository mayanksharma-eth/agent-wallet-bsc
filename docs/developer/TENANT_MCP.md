# Tenant MCP

Enable `MANDATE_TENANT_MCP_ENABLED=true` after validation. The endpoint is
`POST /v1/mcp`, using stateless Streamable HTTP and JSON-RPC 2.0. The negotiated
protocol is `2025-06-18`. Send `Accept: application/json, text/event-stream` and,
after initialization, `MCP-Protocol-Version: 2025-06-18`. Responses use JSON;
supported notifications return an empty 202. A standalone GET stream is not
provided. This transport is compatible with the official TypeScript MCP client.

Configure your client with the endpoint and a scoped Bearer credential containing
`mcp:use` plus only the REST capabilities it needs. `tools/list` filters by scopes.
Calling an unlisted mutation directly still checks its scope. Browser Origins
must be explicitly allowlisted. Credentials, signatures and private keys do not
belong in prompts, URLs or logs.

Tools cover policy reading/evaluation/creation, intent preparation/simulation,
external signature submission, once-only execution, receipts, order lifecycles,
read-only reconciliation and enabled Safe lifecycles. There are no wallet-signing,
impersonation, key-management or funding tools. Safe operations require real
owner signatures collected outside MCP. Orders require the external EOA witness.
The server does not turn tool access into financial authorization.

Every mutation argument requires an explicit `idempotencyKey`. Tools route to
the corresponding REST controller with the same tenant, scopes, resource path and
idempotency key. A response lost through MCP can be retrieved through REST using
that same key and body. Never change keys to resubmit an ambiguous financial
operation. `isError` tool responses contain fixed error codes/messages and a
request ID; tenant resource denial reveals no foreign resource existence.

The old `/sse` and `/mcp/*` shared-demo tools are disabled by default. Even when
explicitly enabled for an operator, they require the owner token and reject
browser Origins. Tenant Bearer credentials cannot access them.

Run `npm ci --ignore-scripts --prefix scripts/integration` and
`node scripts/integration/test-tenant-mcp.mjs` against the isolated review stack.
Set `MANDATE_TEST_BASE_URL`, `MANDATE_TEST_SECONDARY_URL` and `MANDATE_MCP_REPORT`
to test two application JVMs and save a sanitized report. This verifies official
client initialization, scope/tenant isolation, unsigned-execution refusal,
REST/MCP idempotency and the combined guest-address quota.
