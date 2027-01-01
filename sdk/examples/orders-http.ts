/** HTTP companion example for immutable SDK 0.3. Not an exported SDK API.
 * No automatic signing, activation, retries or funding. Persist each supplied key.
 */
export type OrderState = "DRAFT" | "AUTHORIZED" | "APPROVING" | "OPEN" | "EXECUTING" | "CANCELLING" | "FILLED" | "CANCELLED" | "EXPIRED" | "UNKNOWN" | "RESET";
export interface OrderInput {
  policyId: string; wallet: string; expiresInSeconds: number; allowImmediateTrigger: boolean;
  order: { orderType: "LIMIT" | "STOP_LOSS"; tokenIn: string; tokenOut: string; amount: string; priceToken: string; direction: "rises" | "drops"; triggerPrice?: string; triggerChangePercent?: string; slippageBps: number };
}
export interface OrderRecord {
  id: string; policyId: string; policyVersion: number; status: OrderState; chainId: 31337; settlement: string;
  order: { signer: string; tokenIn: string; tokenOut: string; amountIn: string; minAmountOut: string; nonce: string; deadline: number; orderType: "LIMIT" | "STOP_LOSS"; oracle: string; triggerPrice: string; direction: "ABOVE" | "BELOW" };
  spendingAdmission?: { state: "HELD" | "COMMITTED" | "RELEASED"; amountRaw: string; token: string };
  transactionHash?: string; chainEvidence?: Record<string, unknown>; message?: string;
}
export interface OrderAuthorization {
  id: string; wallet: string; status: OrderState; typedData: {
    domain: { name: string; chainId: 31337; verifyingContract: string; version?: string };
    primaryType: "PermitWitnessTransferFrom" | "CancelOrder";
    types: Record<string, { name: string; type: string }[]>; message: Record<string, unknown>;
  };
}
export interface OrderCancellation extends OrderAuthorization { challengeId: string }
export interface OrderHttpOptions { baseUrl: string; apiKey?: string; fetch?: typeof globalThis.fetch }
export function orderHttp(options: OrderHttpOptions) {
  const base = new URL(options.baseUrl);
  if (!(base.protocol === "https:" || base.protocol === "http:" && ["localhost", "127.0.0.1"].includes(base.hostname)) || base.username || base.password || base.pathname !== "/" || base.search || base.hash)
    throw new Error("Use a first-party HTTPS or loopback sandbox origin.");
  const transport = options.fetch ?? globalThis.fetch;
  async function request<T>(path: string, body?: unknown, key?: string): Promise<T> {
    if (body !== undefined && (!key || !/^[A-Za-z0-9._:-]{8,128}$/.test(key))) throw new Error("Supply the persisted operation key before a mutation.");
    const response = await transport(base.origin + "/v1" + path, {
      method: body === undefined ? "GET" : "POST", redirect: "error", credentials: "omit", cache: "no-store",
      headers: { ...(options.apiKey ? { Authorization: "Bearer " + options.apiKey } : {}), ...(body === undefined ? {} : { "Content-Type": "application/json", "Idempotency-Key": key! }) },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }), signal: AbortSignal.timeout(180000),
    });
    const value = await response.json() as T & { error?: { code?: string; requestId?: string } };
    if (!response.ok) throw new Error("Order HTTP " + response.status + ": " + (value.error?.code ?? "REQUEST_FAILED") + "; request " + (value.error?.requestId ?? "unavailable") + ". Inspect status before any further mutation.");
    return value;
  }
  function id(value: string): string { if (!/^[1-9][0-9]{0,79}$/.test(value)) throw new Error("Use the exact numeric order ID."); return value; }
  return Object.freeze({
    capabilities: () => request<{ chainId: number; orders: { enabled: boolean; settlement: string } }>("/capabilities"),
    list: () => request<{ items: OrderRecord[]; hasMore: boolean }>("/orders?limit=20"),
    get: (resourceId: string) => request<OrderRecord>("/orders/" + id(resourceId)),
    oracles: () => request<{ chainId: 31337; oracles: unknown[] }>("/orders/oracles"),
    create: (input: OrderInput, key: string) => request<OrderRecord>("/orders", input, key),
    prepareAuthorization: (resourceId: string, key: string) => request<OrderAuthorization>("/orders/" + id(resourceId) + "/authorize", {}, key),
    submitAuthorization: (resourceId: string, signature: string, key: string) => request<{ id: string; status: "AUTHORIZED" }>("/orders/" + id(resourceId) + "/authorize", { signature }, key),
    activate: (resourceId: string, key: string) => request<OrderRecord>("/orders/" + id(resourceId) + "/activate", {}, key),
    prepareOrDiscardCancellation: (resourceId: string, key: string) => request<OrderCancellation | OrderRecord>("/orders/" + id(resourceId) + "/cancel", {}, key),
    submitCancellation: (resourceId: string, challengeId: string, signature: string, key: string) => request<OrderRecord>("/orders/" + id(resourceId) + "/cancel", { challengeId, signature }, key),
    reconcile: (resourceId: string, key: string) => request<{ id: string; status: OrderState; transactionSubmission: false; reconciliation: { outcome: string; detail: string } }>("/orders/" + id(resourceId) + "/reconcile", {}, key),
  });
}

// Safe runnable entry point: capability inspection and, with a credential, own
// order listing only. Importing this example performs no requests.
const env = (globalThis as typeof globalThis & { process?: { env: Record<string, string | undefined> } }).process?.env;
if (env?.MANDATE_ORDERS_EXAMPLE_READ === "1") {
  const orders = orderHttp({ baseUrl: env.MANDATE_BASE_URL ?? "https://demo.mandate.fund", ...(env.MANDATE_API_KEY ? { apiKey: env.MANDATE_API_KEY } : {}) });
  const capabilities = await orders.capabilities();
  if (capabilities.chainId !== 31337 || !capabilities.orders.enabled) throw new Error("Private-fork tenant orders are unavailable.");
  console.log({ chainId: capabilities.chainId, ordersEnabled: true, settlement: capabilities.orders.settlement });
  if (env.MANDATE_API_KEY) console.log(await orders.list());
}
