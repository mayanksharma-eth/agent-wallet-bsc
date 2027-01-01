/** Mandate's sandbox API. Application credentials never replace wallet signatures. */
export interface PolicyConfiguration {
  maxSlippageBps: number;
  perTradeCap: Record<string, string>;
  routing?: "best" | "split" | "competition";
}
export interface Policy {
  id: string;
  version: number;
  revoked: boolean;
  configuration: PolicyConfiguration;
}
/** Optional application constraints. Null allowlists are unrestricted; empty arrays deny all. */
export interface PolicyConstraints {
  dailyTokenCap?: Record<string, string>;
  allowedOutputTokens?: string[] | null;
  allowedProtocols?: string[] | null;
  maxTradeUSD?: string | null;
  dailyLimitUSD?: string | null;
}
export interface PolicyConstraintsResource { policyId: string; policyVersion: number; constraints: PolicyConstraints }
/** Conservative maximum authorized input, not a measured wallet balance or actual input-spent total. */
export interface PolicySpending {
  policyId: string; utcDay: string; accounting: "authorized_input_maximum"; units: "raw_token_units";
  held: Record<string, string>; committed: Record<string, string>; unresolvedHoldsCarryForward: true;
  usd?: { units: "micro_usd"; held: string; committed: string; unvaluedAdmissions: number };
}
export interface Intent {
  action: "swap" | "wrap";
  tokenIn: string;
  tokenOut: string;
  amount: string;
  slippageBps?: number;
}
export type EvaluationIntent = Omit<Intent, "action"> & { action: Intent["action"] | "transfer" };
export interface PolicyDecision {
  policyId: string;
  policyVersion: number;
  allowed: boolean;
  reasons: string[];
  stage: "preflight";
  enforcement: "application";
  marketQuoteChecked: false;
  walletAuthorizationRequired: true;
}
export interface SimulationResult { received: string | null; tokenOut: string; minOut: string; route: string; reasons: string[] }
export type ExecutionStatus = "DRAFT" | "AUTHORIZED" | "EXECUTING" | "FILLED" | "PARTIAL" | "BLOCKED" | "UNKNOWN";
export interface SwapIntent {
  tokenIn: string; tokenOut: string; amountIn: string; minAmountOut: string;
  nonce: string; deadline: number; allowPartialFill: boolean;
}
export interface SwapDraft {
  id: string; tokenIn: string; tokenOut: string; amountIn: string;
  minOut: string; quotedOut: string; route: string; slippage: string;
  partial: boolean; deadline: number; domain: string; intent: SwapIntent; wallet: string;
}
export interface Trade {
  id: number; createdAt: string; status: string; tokenIn: string; tokenOut: string;
  amountIn: string; route: string | null; quotedOut: string | null; minAmountOut: string;
  realizedOut: string | null; nonce: string; txHash: string | null; reasons: string; wallet: string;
}
export interface ChainTransactionEvidence {
  transactionHash: string; from: string | null; to: string | null;
  operation: "approval" | "execution" | "unknown";
  status: "success" | "reverted" | "pending_or_unavailable";
  blockHash: string | null; blockNumber: string | null; gasUsed: string | null;
}
export interface ChainEvidence {
  source: "rpc"; chainId: 31337; observedAt: string; coverage: "observed_transactions";
  completeness: "complete" | "partial" | "unavailable";
  gasUsed: string | null; transactions: ChainTransactionEvidence[];
}
export interface ExecutionRecord {
  recordType: "application"; chainId: 31337; settlementStatus: string;
  trade?: Trade; message?: string; chainEvidence?: ChainEvidence;
}
export interface SpendingAdmission {
  utcDay: string; token: string; amountRaw: string; state: "HELD" | "COMMITTED" | "RELEASED";
  usdMicro?: string;
  valuation?: { token: string; amountRaw: string; usdMicro: string; sourceChainId: 56; price: {
    feed: string; description: string; answer: string; decimals: number; roundId: string;
    updatedAt: number; observedAt: number; blockNumber: string; blockHash: string; blockTimestamp: number; maxAgeSeconds: number;
  } };
}
export interface IntentResource {
  id: string; policyId: string; policyVersion: number; status: ExecutionStatus; wallet: string;
  draft: SwapDraft; simulation?: SimulationResult; execution?: ExecutionRecord; spendingAdmission?: SpendingAdmission;
}
export interface AuthorizationPayload {
  domain: { name: "AgentWallet"; version: "1"; chainId: 31337 };
  primaryType: "SwapIntent";
  types: Record<string, { name: string; type: string }[]>;
  message: SwapIntent;
}
export interface PreparedAuthorization { id: string; wallet: string; typedData: AuthorizationPayload; status: ExecutionStatus }
export interface WalletAdapter {
  getAddress(): Promise<string>;
  signAuthorization(payload: AuthorizationPayload): Promise<string>;
}
export interface PolicyEngine { evaluate(input: { policyId: string; intent: EvaluationIntent }): Promise<PolicyDecision> }
/** Submit a signature already produced by the named wallet. No server signing method exists. */
export interface ExecutionAdapter {
  simulate(id: string): Promise<SimulationResult>;
  submitAuthorization(id: string, signature: string): Promise<{ id: string; status: "AUTHORIZED" }>;
  execute(id: string): Promise<IntentResource>;
}
export interface Session { id: string; policyId: string; expiresAt: number }
export interface Capabilities {
  environment: "sandbox"; chainId: 31337; policyEnforcement: "application";
  walletAuthorization: "external_eip712_signature"; supported: string[]; unavailable: string[];
  tokens: Record<string, { address: string; decimals: number }>; executionProviders: string[];
  routing: "best" | "split" | "competition";
  analyticsEnabled: boolean;
  usdValuation?: { sourceChainId: 56; configured: boolean; tokens: string[]; basis: "live_oracle_reference_input"; freshnessRequired: true };
}
export interface Page<T> { items: T[]; offset: number; limit: number; hasMore: boolean }
export interface MandateOptions {
  apiKey?: string;
  environment: "sandbox";
  baseUrl?: string;
  timeoutMs?: number;
  /** GET requests only; mutations are never automatically retried. */
  maxReadRetries?: number;
  fetch?: typeof globalThis.fetch;
}
export interface MutationOptions { idempotencyKey?: string }
export type ApplicationScope = "policies:read" | "policies:write" | "policies:evaluate" | "intents:read" | "intents:write" | "intents:simulate" | "intents:authorize" | "intents:execute" | "executions:read";
export interface OwnershipChallenge { id: string; wallet: string; message: string; expiresAt: number }
export interface DeveloperLogin { token: string; wallet: string; expiresAt: number; scopes: string[] }
export interface DeveloperKey { id: string; name: string; scopes: ApplicationScope[]; kind: "application"; createdAt: number; expiresAt: number; revoked: boolean }
export interface FundingStatus { status: "NOT_REQUESTED" | "PENDING" | "FUNDED" | "UNKNOWN" | "RESET"; chainId: 31337; wallet?: string; forkBlock?: number; nativeBalance?: string; wrappedAmount?: string; transactionHashes?: string[] }
export class MandateError extends Error {
  constructor(message: string, readonly code: string, readonly status?: number, readonly requestId?: string,
              readonly retryAfterSeconds?: number) { super(message); this.name = "MandateError"; }
}
function invalid(message: string): never { throw new MandateError(message, "INVALID_REQUEST"); }
function record(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw new MandateError("Invalid API response", "INVALID_RESPONSE");
  return value as Record<string, unknown>;
}
function requireString(value: unknown): string {
  if (typeof value !== "string") throw new MandateError("Invalid API response string", "INVALID_RESPONSE");
  return value;
}
function requireInteger(value: unknown): number {
  if (!Number.isSafeInteger(value)) throw new MandateError("Invalid API response integer", "INVALID_RESPONSE");
  return value as number;
}
function requireBoolean(value: unknown): boolean {
  if (typeof value !== "boolean") throw new MandateError("Invalid API response boolean", "INVALID_RESPONSE");
  return value;
}
function stringArray(value: unknown): string[] {
  if (!Array.isArray(value) || !value.every(x => typeof x === "string")) throw new MandateError("Invalid API response list", "INVALID_RESPONSE");
  return value;
}
function decimal(value: unknown, name: string): asserts value is string {
  if (typeof value !== "string" || !/^[0-9]{1,78}(\.[0-9]{1,18})?$/.test(value)) invalid(`${name} must be a decimal string in token units`);
}
function config(input: PolicyConfiguration): PolicyConfiguration {
  if (!input || !Number.isInteger(input.maxSlippageBps) || input.maxSlippageBps < 0 || input.maxSlippageBps > 10000) invalid("maxSlippageBps must be 0–10000");
  if (!input.perTradeCap || typeof input.perTradeCap !== "object" || Array.isArray(input.perTradeCap)) invalid("perTradeCap is required");
  if (Object.keys(input).some(k => !["maxSlippageBps", "perTradeCap", "routing"].includes(k))) invalid("Unsupported policy field");
  for (const [token, amount] of Object.entries(input.perTradeCap)) { if (!token || token.length > 42) invalid("Invalid token"); decimal(amount, token); }
  if (input.routing !== undefined && !["best", "split", "competition"].includes(input.routing)) invalid("Unsupported routing");
  return input;
}
function constraints(input: PolicyConstraints): PolicyConstraints {
  const v = record(input);
  if (Object.keys(v).some(k => !["dailyTokenCap", "allowedOutputTokens", "allowedProtocols", "maxTradeUSD", "dailyLimitUSD"].includes(k))) invalid("Unsupported constraint field");
  const result: PolicyConstraints = { dailyTokenCap: {}, allowedOutputTokens: null, allowedProtocols: null };
  if (v.dailyTokenCap !== undefined) {
    const caps = record(v.dailyTokenCap);
    if (Object.keys(caps).length > 64) invalid("Too many daily caps");
    for (const [token, amount] of Object.entries(caps)) {
      if (!token || token.length > 42) invalid("Invalid daily cap token"); decimal(amount, token);
      Object.defineProperty(result.dailyTokenCap!, token, { value: amount, enumerable: true });
    }
  }
  for (const field of ["allowedOutputTokens", "allowedProtocols"] as const) {
    if (v[field] === undefined || v[field] === null) continue;
    const values = stringArray(v[field]);
    if (values.length > 64 || new Set(values).size !== values.length || values.some(x => !x || x.length > 80)) invalid("Invalid or duplicate constraint allowlist entry");
    result[field] = [...values];
  }
  for (const field of ["maxTradeUSD", "dailyLimitUSD"] as const) {
    if (v[field] === undefined) continue;
    if (v[field] !== null && (typeof v[field] !== "string" || !/^[0-9]{1,12}(\.[0-9]{1,6})?$/.test(v[field] as string))) invalid("USD limits require exact non-negative decimal strings with at most 6 fractional digits");
    result[field] = v[field] as string | null;
  }
  return result;
}
function constraintsResource(value: unknown): PolicyConstraintsResource {
  const v = record(value), version = requireInteger(v.policyVersion);
  if (version < 1) throw new MandateError("Invalid policy version", "INVALID_RESPONSE");
  return { policyId: requireString(v.policyId), policyVersion: version, constraints: constraints(record(v.constraints)) };
}
function spending(value: unknown): PolicySpending {
  const v = record(value);
  if (v.accounting !== "authorized_input_maximum" || v.units !== "raw_token_units" || v.unresolvedHoldsCarryForward !== true || !/^\d{4}-\d{2}-\d{2}$/.test(requireString(v.utcDay))) throw new MandateError("Unsupported spending accounting", "INVALID_RESPONSE");
  const amounts = (value: unknown): Record<string, string> => {
    const result: Record<string, string> = {};
    for (const [token, raw] of Object.entries(record(value))) {
      if (typeof raw !== "string" || !/^[0-9]+$/.test(raw)) throw new MandateError("Spending must use exact raw-unit strings", "INVALID_RESPONSE");
      Object.defineProperty(result, token, { value: raw, enumerable: true });
    }
    return result;
  };
  const result: PolicySpending = { policyId: requireString(v.policyId), utcDay: v.utcDay as string, accounting: "authorized_input_maximum", units: "raw_token_units", held: amounts(v.held), committed: amounts(v.committed), unresolvedHoldsCarryForward: true };
  if (v.usd !== undefined) {
    const usd = record(v.usd), exact = amounts({ held: usd.held, committed: usd.committed });
    if (usd.units !== "micro_usd" || requireInteger(usd.unvaluedAdmissions) < 0) throw new MandateError("Invalid USD accounting", "INVALID_RESPONSE");
    result.usd = { units: "micro_usd", held: requireString(exact.held), committed: requireString(exact.committed), unvaluedAdmissions: usd.unvaluedAdmissions as number };
  }
  return result;
}
function intent<T extends EvaluationIntent>(input: T, evaluation = false): T {
  if (!input || !(evaluation ? ["swap", "wrap", "transfer"] : ["swap", "wrap"]).includes(input.action) || typeof input.tokenIn !== "string" || typeof input.tokenOut !== "string") invalid("Invalid intent");
  if (Object.keys(input).some(k => !["action", "tokenIn", "tokenOut", "amount", "slippageBps"].includes(k))) invalid("Unsupported intent field");
  decimal(input.amount, "amount");
  if (BigInt(input.amount.replace(".", "")) === 0n) invalid("amount must be positive");
  if (input.slippageBps !== undefined && (!Number.isInteger(input.slippageBps) || input.slippageBps < 0 || input.slippageBps > 10000)) invalid("slippageBps must be 0–10000");
  return input;
}
function policy(value: unknown): Policy {
  const v = record(value), c = record(v.configuration), caps = record(c.perTradeCap);
  const parsed: PolicyConfiguration = { maxSlippageBps: requireInteger(c.maxSlippageBps), perTradeCap: {} };
  for (const [k, a] of Object.entries(caps)) {
    if (typeof a !== "string") throw new MandateError("API must encode token caps as decimal strings", "INVALID_RESPONSE");
    parsed.perTradeCap[k] = a;
  }
  if (c.routing !== undefined) parsed.routing = requireString(c.routing) as PolicyConfiguration["routing"];
  config(parsed);
  return { id: requireString(v.id), version: requireInteger(v.version), revoked: requireBoolean(v.revoked), configuration: parsed };
}
function decision(value: unknown): PolicyDecision {
  const v = record(value);
  if (v.stage !== "preflight" || v.enforcement !== "application" || v.marketQuoteChecked !== false || v.walletAuthorizationRequired !== true) throw new MandateError("Unsupported policy decision", "INVALID_RESPONSE");
  return { policyId: requireString(v.policyId), policyVersion: requireInteger(v.policyVersion), allowed: requireBoolean(v.allowed), reasons: stringArray(v.reasons), stage: "preflight", enforcement: "application", marketQuoteChecked: false, walletAuthorizationRequired: true };
}
function simulation(value: unknown): SimulationResult {
  const v = record(value);
  return { received: v.received === null ? null : requireString(v.received), tokenOut: requireString(v.tokenOut), minOut: requireString(v.minOut), route: requireString(v.route), reasons: stringArray(v.reasons) };
}
function swapIntent(value: unknown): SwapIntent {
  const v = record(value);
  for (const key of ["tokenIn", "tokenOut"]) if (!/^0x[0-9a-fA-F]{40}$/.test(requireString(v[key]))) throw new MandateError("Invalid intent address", "INVALID_RESPONSE");
  for (const key of ["amountIn", "minAmountOut", "nonce"]) if (!/^[0-9]{1,78}$/.test(requireString(v[key])) || BigInt(v[key] as string) >= 2n ** 256n) throw new MandateError("Invalid intent integer", "INVALID_RESPONSE");
  return { tokenIn: v.tokenIn as string, tokenOut: v.tokenOut as string, amountIn: v.amountIn as string, minAmountOut: v.minAmountOut as string, nonce: v.nonce as string, deadline: requireInteger(v.deadline), allowPartialFill: requireBoolean(v.allowPartialFill) };
}
function chainEvidence(value: unknown): ChainEvidence {
  const v = record(value);
  if (v.source !== "rpc" || v.chainId !== 31337 || v.coverage !== "observed_transactions"
      || !["complete", "partial", "unavailable"].includes(requireString(v.completeness))
      || !Number.isFinite(Date.parse(requireString(v.observedAt))) || !Array.isArray(v.transactions))
    throw new MandateError("Invalid RPC evidence", "INVALID_RESPONSE");
  const quantity = (input: unknown): string | null => {
    if (input === null) return null;
    if (typeof input !== "string" || !/^[0-9]{1,78}$/.test(input)) throw new MandateError("Invalid RPC gas or block quantity", "INVALID_RESPONSE");
    return input;
  };
  const hex = (input: unknown, length: number): string => {
    const text = requireString(input);
    if (!new RegExp(`^0x[0-9a-fA-F]{${length}}$`).test(text)) throw new MandateError("Invalid RPC evidence hash or address", "INVALID_RESPONSE");
    return text;
  };
  const transactions: ChainTransactionEvidence[] = v.transactions.map(value => {
    const t = record(value);
    const operation = requireString(t.operation) as ChainTransactionEvidence["operation"];
    const status = requireString(t.status) as ChainTransactionEvidence["status"];
    if (!["approval", "execution", "unknown"].includes(operation) || !["success", "reverted", "pending_or_unavailable"].includes(status))
      throw new MandateError("Invalid RPC transaction state", "INVALID_RESPONSE");
    const transaction = { transactionHash: hex(t.transactionHash, 64), from: t.from === null ? null : hex(t.from, 40),
      to: t.to === null ? null : hex(t.to, 40), operation, status,
      blockHash: t.blockHash === null ? null : hex(t.blockHash, 64), blockNumber: quantity(t.blockNumber), gasUsed: quantity(t.gasUsed) };
    const metadata = [transaction.blockHash, transaction.blockNumber, transaction.gasUsed];
    if (status === "pending_or_unavailable" ? metadata.some(x => x !== null) : metadata.some(x => x === null))
      throw new MandateError("Inconsistent RPC transaction evidence", "INVALID_RESPONSE");
    return transaction;
  });
  if (new Set(transactions.map(t => t.transactionHash.toLowerCase())).size !== transactions.length)
    throw new MandateError("Duplicate RPC transaction evidence", "INVALID_RESPONSE");
  const gasUsed = quantity(v.gasUsed);
  const complete = transactions.length > 0 && transactions.every(t => t.status !== "pending_or_unavailable");
  const expected = transactions.length === 0 ? "unavailable" : complete ? "complete" : "partial";
  if (v.completeness !== expected || (complete ? gasUsed === null || BigInt(gasUsed) !== transactions.reduce((sum, t) => sum + BigInt(t.gasUsed!), 0n) : gasUsed !== null))
    throw new MandateError("Inconsistent RPC gas total", "INVALID_RESPONSE");
  return { source: "rpc", chainId: 31337, observedAt: v.observedAt as string, coverage: "observed_transactions",
    completeness: v.completeness as ChainEvidence["completeness"], gasUsed, transactions };
}
function spendingAdmission(value: unknown): SpendingAdmission {
  const v = record(value), state = requireString(v.state);
  const raw = (input: unknown): string => { const text = requireString(input); if (!/^[0-9]+$/.test(text)) throw new MandateError("Invalid exact admission quantity", "INVALID_RESPONSE"); return text; };
  if (!["HELD", "COMMITTED", "RELEASED"].includes(state) || !/^\d{4}-\d{2}-\d{2}$/.test(requireString(v.utcDay))) throw new MandateError("Invalid admission state", "INVALID_RESPONSE");
  const result: SpendingAdmission = { utcDay: v.utcDay as string, token: requireString(v.token), amountRaw: raw(v.amountRaw), state: state as SpendingAdmission["state"] };
  if (v.usdMicro !== undefined) result.usdMicro = raw(v.usdMicro);
  if (v.valuation !== undefined) {
    const q = record(v.valuation), p = record(q.price);
    if (q.sourceChainId !== 56 || q.token !== result.token || q.amountRaw !== result.amountRaw || !/^0x[0-9a-fA-F]{40}$/.test(requireString(p.feed)) || !/^0x[0-9a-fA-F]{64}$/.test(requireString(p.blockHash))) throw new MandateError("Invalid USD observation source", "INVALID_RESPONSE");
    const decimals = requireInteger(p.decimals);
    if (decimals < 0 || decimals > 18 || BigInt(raw(p.answer)) <= 0n) throw new MandateError("Invalid USD feed answer", "INVALID_RESPONSE");
    result.valuation = { token: result.token, amountRaw: result.amountRaw, usdMicro: raw(q.usdMicro), sourceChainId: 56, price: {
      feed: p.feed as string, description: requireString(p.description), answer: raw(p.answer), decimals, roundId: raw(p.roundId), updatedAt: requireInteger(p.updatedAt), observedAt: requireInteger(p.observedAt), blockNumber: raw(p.blockNumber), blockHash: p.blockHash as string, blockTimestamp: requireInteger(p.blockTimestamp), maxAgeSeconds: requireInteger(p.maxAgeSeconds),
    } };
  }
  return result;
}
function resource(value: unknown): IntentResource {
  const v = record(value), d = record(v.draft);
  const status = requireString(v.status) as ExecutionStatus;
  if (!["DRAFT", "AUTHORIZED", "EXECUTING", "FILLED", "PARTIAL", "BLOCKED", "UNKNOWN"].includes(status)) throw new MandateError("Unsupported execution status", "INVALID_RESPONSE");
  const draft: SwapDraft = { id: requireString(d.id), tokenIn: requireString(d.tokenIn), tokenOut: requireString(d.tokenOut), amountIn: requireString(d.amountIn), minOut: requireString(d.minOut), quotedOut: requireString(d.quotedOut), route: requireString(d.route), slippage: requireString(d.slippage), partial: requireBoolean(d.partial), deadline: requireInteger(d.deadline), domain: requireString(d.domain), intent: swapIntent(d.intent), wallet: requireString(d.wallet) };
  const result: IntentResource = { id: requireString(v.id), policyId: requireString(v.policyId), policyVersion: requireInteger(v.policyVersion), wallet: requireString(v.wallet), status, draft };
  if (v.spendingAdmission !== undefined) result.spendingAdmission = spendingAdmission(v.spendingAdmission);
  if (v.simulation !== undefined) result.simulation = simulation(v.simulation);
  if (v.execution !== undefined) {
    const e = record(v.execution);
    if (e.recordType !== "application" || e.chainId !== 31337) throw new MandateError("Unsupported execution record", "INVALID_RESPONSE");
    const execution: ExecutionRecord = { recordType: "application", chainId: 31337, settlementStatus: requireString(e.settlementStatus) };
    if (e.message !== undefined) execution.message = requireString(e.message);
    if (e.chainEvidence !== undefined) execution.chainEvidence = chainEvidence(e.chainEvidence);
    if (e.trade !== undefined) {
      const t = record(e.trade);
      execution.trade = { id: requireInteger(t.id), createdAt: requireString(t.createdAt), status: requireString(t.status), tokenIn: requireString(t.tokenIn), tokenOut: requireString(t.tokenOut), amountIn: requireString(t.amountIn), minAmountOut: requireString(t.minAmountOut), nonce: requireString(t.nonce), wallet: requireString(t.wallet), reasons: requireString(t.reasons), route: t.route === null ? null : requireString(t.route), quotedOut: t.quotedOut === null ? null : requireString(t.quotedOut), realizedOut: t.realizedOut === null ? null : requireString(t.realizedOut), txHash: t.txHash === null ? null : requireString(t.txHash) };
    }
    result.execution = execution;
  }
  return result;
}
function session(value: unknown): Session {
  const v = record(value); return { id: requireString(v.id), policyId: requireString(v.policyId), expiresAt: requireInteger(v.expiresAt) };
}
function identifier(value: string): string {
  if (typeof value !== "string" || !/^[A-Za-z0-9-]{1,80}$/.test(value)) invalid("Invalid resource ID");
  return encodeURIComponent(value);
}
function externalAddress(value: unknown): string {
  const address = requireString(value); if (!/^0x[0-9a-fA-F]{40}$/.test(address)) invalid("Invalid external wallet address"); return address;
}
function ownershipChallenge(value: unknown): OwnershipChallenge {
  const v = record(value); return { id: requireString(v.id), wallet: externalAddress(v.wallet), message: requireString(v.message), expiresAt: requireInteger(v.expiresAt) };
}
const applicationScopes = new Set<ApplicationScope>(["policies:read", "policies:write", "policies:evaluate", "intents:read", "intents:write", "intents:simulate", "intents:authorize", "intents:execute", "executions:read"]);
function keyScopes(value: unknown): ApplicationScope[] {
  const scopes = stringArray(value);
  if (!scopes.length || new Set(scopes).size !== scopes.length || scopes.some(scope => !applicationScopes.has(scope as ApplicationScope))) invalid("Unsupported or duplicate application scopes");
  return scopes as ApplicationScope[];
}
function developerKey(value: unknown): DeveloperKey {
  const v = record(value); if (v.kind !== "application") throw new MandateError("Invalid developer key kind", "INVALID_RESPONSE");
  return { id: requireString(v.id), name: requireString(v.name), scopes: keyScopes(v.scopes), kind: "application", createdAt: requireInteger(v.createdAt), expiresAt: requireInteger(v.expiresAt), revoked: requireBoolean(v.revoked) };
}
function ownershipSignature(signature: string): string {
  if (!/^0x[0-9a-fA-F]{130}$/.test(signature)) invalid("Expected a 65-byte ownership signature"); return signature;
}
function fundingStatus(value: unknown): FundingStatus {
  const v = record(value), status = requireString(v.status);
  if (v.chainId !== 31337 || !["NOT_REQUESTED", "PENDING", "FUNDED", "UNKNOWN", "RESET"].includes(status)) throw new MandateError("Invalid fork funding status", "INVALID_RESPONSE");
  const result: FundingStatus = { status: status as FundingStatus["status"], chainId: 31337 };
  if (v.wallet !== undefined) result.wallet = externalAddress(v.wallet);
  if (v.forkBlock !== undefined) result.forkBlock = requireInteger(v.forkBlock);
  if (status === "FUNDED") {
    if (!result.wallet) throw new MandateError("Missing funded wallet", "INVALID_RESPONSE");
    decimal(v.nativeBalance, "nativeBalance"); decimal(v.wrappedAmount, "wrappedAmount");
    result.nativeBalance = v.nativeBalance; result.wrappedAmount = v.wrappedAmount;
    result.transactionHashes = stringArray(v.transactionHashes);
    if (!result.transactionHashes.length || result.transactionHashes.some(hash => !/^0x[0-9a-fA-F]{64}$/.test(hash))) throw new MandateError("Invalid funding transaction hashes", "INVALID_RESPONSE");
  }
  return result;
}
export class Mandate {
  private readonly url: string;
  private readonly transport: typeof globalThis.fetch;
  private readonly timeout: number;
  private readonly retries: number;
  private readonly apiKey?: string;
  constructor(options: MandateOptions) {
    if (options.environment !== "sandbox") invalid("Only sandbox is supported");
    const url = new URL(options.baseUrl ?? "https://demo.mandate.fund");
    if (!(url.protocol === "https:" || (url.protocol === "http:" && ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname))) || url.username || url.password || url.search || url.hash || url.pathname !== "/") invalid("baseUrl must be an HTTPS origin, or localhost HTTP");
    this.url = url.origin; this.transport = options.fetch ?? globalThis.fetch;
    this.apiKey = options.apiKey;
    this.timeout = options.timeoutMs ?? 65000; this.retries = options.maxReadRetries ?? 0;
    if (!Number.isInteger(this.timeout) || this.timeout < 1 || this.timeout > 300000 || !Number.isInteger(this.retries) || this.retries < 0 || this.retries > 2) invalid("Invalid timeout or retry configuration");
  }
  readonly auth = {
    challenge: (wallet: string): Promise<OwnershipChallenge> => this.request("POST", "/auth/challenge", { wallet: externalAddress(wallet) }, ownershipChallenge),
    verify: (challengeId: string, signature: string): Promise<DeveloperLogin> => this.request("POST", "/auth/verify", { challengeId: identifier(challengeId), signature: ownershipSignature(signature) }, value => {
      const v = record(value); return { token: requireString(v.token), wallet: externalAddress(v.wallet), expiresAt: requireInteger(v.expiresAt), scopes: stringArray(v.scopes) };
    }),
    logout: (): Promise<{ signedOut: true }> => this.request("POST", "/auth/logout", {}, value => {
      if (record(value).signedOut !== true) throw new MandateError("Sign-out was not confirmed", "INVALID_RESPONSE"); return { signedOut: true };
    }),
  };
  readonly keys = {
    create: (input: { name: string; scopes: ApplicationScope[]; expiresInDays: number }, options?: MutationOptions): Promise<{ token: string; key: DeveloperKey }> => {
      if (!input.name || input.name.length > 80 || /[\u0000-\u001f\u007f]/.test(input.name)) invalid("Key name must contain 1–80 printable characters");
      if (!Number.isInteger(input.expiresInDays) || input.expiresInDays < 1 || input.expiresInDays > 90) invalid("Key expiry must be 1–90 days");
      return this.request("POST", "/keys", { ...input, scopes: keyScopes(input.scopes) }, value => {
        const v = record(value); return { token: requireString(v.token), key: developerKey(v.key) };
      }, options);
    },
    list: (options: { offset?: number; limit?: number } = {}): Promise<Page<DeveloperKey>> => {
      const offset = options.offset ?? 0, limit = options.limit ?? 20;
      if (!Number.isInteger(offset) || offset < 0 || offset > 1000000 || !Number.isInteger(limit) || limit < 1 || limit > 100) invalid("Invalid key pagination");
      return this.request("GET", `/keys?offset=${offset}&limit=${limit}`, undefined, value => {
        const v = record(value); if (!Array.isArray(v.items)) throw new MandateError("Invalid key list", "INVALID_RESPONSE"); return { items: v.items.map(developerKey), offset: requireInteger(v.offset), limit: requireInteger(v.limit), hasMore: requireBoolean(v.hasMore) };
      });
    },
    revoke: (id: string, options?: MutationOptions): Promise<{ id: string; revoked: true }> => this.request("POST", `/keys/${identifier(id)}/revoke`, {}, value => {
      const v = record(value); if (v.revoked !== true) throw new MandateError("Revocation was not confirmed", "INVALID_RESPONSE"); return { id: requireString(v.id), revoked: true };
    }, options),
  };
  private async request<T>(method: string, path: string, body: unknown, parse: (value: unknown) => T, options: MutationOptions = {}): Promise<T> {
    if (options.idempotencyKey !== undefined && !/^[A-Za-z0-9._:-]{8,128}$/.test(options.idempotencyKey)) invalid("Invalid idempotencyKey");
    const headers: Record<string, string> = { "Accept": "application/json" };
    if (this.apiKey) headers.Authorization = `Bearer ${this.apiKey}`;
    if (body !== undefined) headers["Content-Type"] = "application/json";
    if (method !== "GET") headers["Idempotency-Key"] = options.idempotencyKey ?? globalThis.crypto.randomUUID();
    for (let attempt = 0; ; attempt++) {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), this.timeout);
      try {
        const response = await this.transport(`${this.url}/v1${path}`, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), signal: controller.signal, redirect: "error", credentials: "omit", cache: "no-store" });
        const value: unknown = await response.json();
        if (!response.ok) {
          const error = record(record(value).error);
          const retryAfter = response.headers.get("Retry-After");
          const failure = new MandateError(requireString(error.message), requireString(error.code), response.status, typeof error.requestId === "string" ? error.requestId : response.headers.get("X-Request-ID") ?? undefined, retryAfter && /^[0-9]+$/.test(retryAfter) ? Number(retryAfter) : undefined);
          if (method === "GET" && attempt < this.retries && [429, 502, 503, 504].includes(response.status)) {
            // Respect long rate-limit delays by returning the error to the caller.
            if ((failure.retryAfterSeconds ?? 0) > 1) throw failure;
            await new Promise(resolve => setTimeout(resolve, failure.retryAfterSeconds ? 1000 : 100 * (attempt + 1)));
            continue;
          }
          throw failure;
        }
        return parse(value);
      } catch (error) {
        if (error instanceof MandateError) throw error;
        if (method === "GET" && attempt < this.retries && !controller.signal.aborted) continue;
        throw new MandateError(controller.signal.aborted ? "Request timed out. For a mutation, retrieve resource status before retrying." : "Network or response failure. Mutation outcome may be unknown; retrieve status before retrying.", controller.signal.aborted ? "TIMEOUT" : "NETWORK_ERROR");
      } finally { clearTimeout(timer); }
    }
  }
  readonly policies = {
    create: (input: PolicyConfiguration, options?: MutationOptions): Promise<Policy> => this.request("POST", "/policies", config(input), policy, options),
    get: (id: string): Promise<Policy> => this.request("GET", `/policies/${identifier(id)}`, undefined, policy),
    constraints: (id: string): Promise<PolicyConstraintsResource> => this.request("GET", `/policies/${identifier(id)}/constraints`, undefined, constraintsResource),
    updateConstraints: (id: string, version: number, input: PolicyConstraints, options?: MutationOptions): Promise<PolicyConstraintsResource> => {
      if (!Number.isSafeInteger(version) || version < 1) invalid("version must be a positive integer");
      return this.request("PATCH", `/policies/${identifier(id)}/constraints`, { version, constraints: constraints(input) }, constraintsResource, options);
    },
    spending: (id: string): Promise<PolicySpending> => this.request("GET", `/policies/${identifier(id)}/spending`, undefined, spending),
    update: (id: string, version: number, configuration: PolicyConfiguration, options?: MutationOptions): Promise<Policy> => {
      if (!Number.isSafeInteger(version) || version < 1) invalid("version must be a positive integer");
      return this.request("PATCH", `/policies/${identifier(id)}`, { version, configuration: config(configuration) }, policy, options);
    },
    revoke: (id: string, version: number, options?: MutationOptions): Promise<Policy> => {
      if (!Number.isSafeInteger(version) || version < 1) invalid("version must be a positive integer");
      return this.request("POST", `/policies/${identifier(id)}/revoke`, { version }, policy, options);
    },
    evaluate: (input: { policyId: string; intent: EvaluationIntent }): Promise<PolicyDecision> => this.request("POST", `/policies/${identifier(input.policyId)}/evaluate`, { intent: intent(input.intent, true) }, decision),
  };
  readonly intents = {
    create: (input: { policyId: string; wallet: string; intent: Intent }, options?: MutationOptions): Promise<IntentResource> => {
      identifier(input.policyId); if (!/^0x[0-9a-fA-F]{40}$/.test(input.wallet)) invalid("Invalid external wallet address");
      return this.request("POST", "/intents", { ...input, intent: intent(input.intent) }, resource, options);
    },
    get: (id: string): Promise<IntentResource> => this.request("GET", `/intents/${identifier(id)}`, undefined, resource),
    simulate: (id: string, options?: MutationOptions): Promise<SimulationResult> => this.request("POST", `/intents/${identifier(id)}/simulate`, {}, simulation, options),
    prepareAuthorization: (id: string, options?: MutationOptions): Promise<PreparedAuthorization> => this.request("POST", `/intents/${identifier(id)}/authorize`, {}, value => {
      const v = record(value), t = record(v.typedData), d = record(t.domain), types = record(t.types);
      if (d.name !== "AgentWallet" || d.version !== "1" || d.chainId !== 31337 || t.primaryType !== "SwapIntent") throw new MandateError("Unexpected authorization domain", "INVALID_RESPONSE");
      for (const fields of Object.values(types)) {
        if (!Array.isArray(fields)) throw new MandateError("Invalid authorization types", "INVALID_RESPONSE");
        fields.forEach(field => { const f = record(field); requireString(f.name); requireString(f.type); });
      }
      const status = requireString(v.status);
      if (status !== "DRAFT" && status !== "AUTHORIZED") throw new MandateError("Invalid authorization state", "INVALID_RESPONSE");
      return { id: requireString(v.id), wallet: requireString(v.wallet), status, typedData: { domain: { name: "AgentWallet", version: "1", chainId: 31337 }, primaryType: "SwapIntent", types: types as AuthorizationPayload["types"], message: swapIntent(t.message) } };
    }, options),
    submitAuthorization: (id: string, signature: string, options?: MutationOptions): Promise<{ id: string; status: "AUTHORIZED" }> => {
      if (!/^0x[0-9a-fA-F]{130}$/.test(signature)) invalid("Expected a 65-byte wallet signature");
      return this.request("POST", `/intents/${identifier(id)}/authorize`, { signature }, value => {
        const v = record(value); if (v.status !== "AUTHORIZED") throw new MandateError("Authorization was not accepted", "INVALID_RESPONSE");
        return { id: requireString(v.id), status: "AUTHORIZED" };
      }, options);
    },
    execute: (id: string, options?: MutationOptions): Promise<IntentResource> => this.request("POST", `/intents/${identifier(id)}/execute`, {}, resource, options),
  };
  readonly executions = {
    get: (id: string): Promise<IntentResource> => this.request("GET", `/executions/${identifier(id)}`, undefined, resource),
    receipt: (id: string): Promise<IntentResource> => this.request("GET", `/executions/${identifier(id)}/receipt`, undefined, resource),
    list: (options: { offset?: number; limit?: number } = {}): Promise<Page<IntentResource>> => {
      const offset = options.offset ?? 0, limit = options.limit ?? 20;
      if (!Number.isInteger(offset) || offset < 0 || offset > 1000000 || !Number.isInteger(limit) || limit < 1 || limit > 100) invalid("Invalid pagination");
      return this.request("GET", `/executions?offset=${offset}&limit=${limit}`, undefined, value => {
        const v = record(value); if (!Array.isArray(v.items)) throw new MandateError("Invalid page", "INVALID_RESPONSE");
        return { items: v.items.map(resource), offset: requireInteger(v.offset), limit: requireInteger(v.limit), hasMore: requireBoolean(v.hasMore) };
      });
    },
  };
  readonly sandbox = {
    fundingChallenge: (wallet: string): Promise<OwnershipChallenge> => this.request("POST", "/sandbox/funding/challenge", { wallet: externalAddress(wallet) }, ownershipChallenge),
    fund: (challengeId: string, signature: string, options?: MutationOptions): Promise<FundingStatus> => this.request("POST", "/sandbox/funding", { challengeId: identifier(challengeId), signature: ownershipSignature(signature) }, fundingStatus, options),
    fundingStatus: (): Promise<FundingStatus> => this.request("GET", "/sandbox/funding", undefined, fundingStatus),
    createSession: (configuration: PolicyConfiguration, options: { constraints?: PolicyConstraints } = {}): Promise<{ session: Session; redirectUrl: string; referenceExpiresIn: number; mode: "policy_locked" }> => this.request("POST", "/sandbox/sessions", { policy: config(configuration), ...(options.constraints === undefined ? {} : { constraints: constraints(options.constraints) }) }, value => {
      const v = record(value);
      if (v.mode !== "policy_locked") throw new MandateError("Unsupported session mode", "INVALID_RESPONSE");
      const url = new URL(requireString(v.redirectUrl));
      if (!(url.protocol === "https:" || (url.protocol === "http:" && ["localhost", "127.0.0.1"].includes(url.hostname)))) throw new MandateError("Unsafe sandbox URL", "INVALID_RESPONSE");
      return { session: session(v.session), redirectUrl: url.href, referenceExpiresIn: requireInteger(v.referenceExpiresIn), mode: "policy_locked" };
    }),
    claim: (reference: string): Promise<{ session: Session; token: string; scopes: string[] }> => {
      if (!/^[a-f0-9]{64}$/.test(reference)) invalid("Invalid sandbox reference");
      return this.request("POST", "/sandbox/sessions/claim", { reference }, value => { const v = record(value); return { session: session(v.session), token: requireString(v.token), scopes: stringArray(v.scopes) }; });
    },
  };
  capabilities(): Promise<Capabilities> {
    return this.request("GET", "/capabilities", undefined, value => {
      const v = record(value), tokens = record(v.tokens);
      if (v.environment !== "sandbox" || v.chainId !== 31337 || v.policyEnforcement !== "application" || v.walletAuthorization !== "external_eip712_signature" || !["best", "split", "competition"].includes(requireString(v.routing))) throw new MandateError("Unsupported server capabilities", "INVALID_RESPONSE");
      for (const token of Object.values(tokens)) { const t = record(token); requireString(t.address); requireInteger(t.decimals); }
      const result: Capabilities = { environment: "sandbox", chainId: 31337, policyEnforcement: "application", walletAuthorization: "external_eip712_signature", supported: stringArray(v.supported), unavailable: stringArray(v.unavailable), tokens: tokens as Capabilities["tokens"], executionProviders: stringArray(v.executionProviders), routing: v.routing as Capabilities["routing"], analyticsEnabled: v.analyticsEnabled === undefined ? false : requireBoolean(v.analyticsEnabled) };
      if (v.usdValuation !== undefined) {
        const usd = record(v.usdValuation);
        if (usd.sourceChainId !== 56 || usd.basis !== "live_oracle_reference_input" || usd.freshnessRequired !== true) throw new MandateError("Unsupported USD valuation capability", "INVALID_RESPONSE");
        result.usdValuation = { sourceChainId: 56, configured: requireBoolean(usd.configured), tokens: stringArray(usd.tokens), basis: "live_oracle_reference_input", freshnessRequired: true };
      }
      return result;
    });
  }
}

/** A supplied wallet provider. The SDK never creates accounts, requests transfers or switches networks. */
export interface Eip1193Provider {
  request(args: { method: string; params?: unknown[] }): Promise<unknown>;
}
export interface ProviderAdapterOptions {
  /** Expected first-party backend origin; required for ownership proofs. */
  origin?: string;
}
export interface ProviderWalletAdapter extends WalletAdapter {
  signOwnership(challenge: OwnershipChallenge, purpose: "login" | "funding"): Promise<string>;
}
const intentFields = [
  ["tokenIn", "address"], ["tokenOut", "address"], ["amountIn", "uint256"], ["minAmountOut", "uint256"],
  ["nonce", "uint256"], ["deadline", "uint256"], ["allowPartialFill", "bool"],
];
/** Binds one account on chain 31337. Account/network changes require a new adapter. */
export function createEip1193Adapter(provider: Eip1193Provider, options: ProviderAdapterOptions = {}): ProviderWalletAdapter {
  if (!provider || typeof provider.request !== "function") invalid("An EIP-1193 provider is required");
  let expectedOrigin: URL | undefined;
  if (options.origin !== undefined) {
    expectedOrigin = new URL(options.origin);
    if (!(expectedOrigin.protocol === "https:" || (expectedOrigin.protocol === "http:" && ["localhost", "127.0.0.1"].includes(expectedOrigin.hostname))) || expectedOrigin.username || expectedOrigin.password || expectedOrigin.search || expectedOrigin.hash || expectedOrigin.pathname !== "/") invalid("origin must be a trusted HTTPS origin or loopback HTTP");
  }
  let bound: string | undefined;
  async function request(method: string, params?: unknown[]): Promise<unknown> {
    try { return await provider.request({ method, ...(params === undefined ? {} : { params }) }); }
    catch (error) {
      if (error instanceof MandateError) throw error;
      throw new MandateError(typeof error === "object" && error !== null && "code" in error && error.code === 4001 ? "Wallet request was declined." : "Wallet request failed.", "WALLET_REQUEST_FAILED");
    }
  }
  async function chain(): Promise<void> {
    const value = await request("eth_chainId");
    if (typeof value !== "string" || !/^0x[0-9a-f]+$/i.test(value) || BigInt(value) !== 31337n) throw new MandateError("Select the private fork, chain 31337, in your wallet.", "CHAIN_MISMATCH");
  }
  async function account(connect: boolean): Promise<string> {
    await chain();
    const value = await request(connect && bound === undefined ? "eth_requestAccounts" : "eth_accounts");
    if (!Array.isArray(value) || typeof value[0] !== "string" || !/^0x[0-9a-fA-F]{40}$/.test(value[0])) throw new MandateError("The wallet did not provide an account.", "WALLET_ACCOUNT_REQUIRED");
    const address = value[0];
    if (bound !== undefined && address.toLowerCase() !== bound.toLowerCase()) throw new MandateError("Wallet account changed; create a new adapter and review a new request.", "WALLET_CHANGED");
    bound ??= address; await chain(); return bound;
  }
  function authorization(payload: AuthorizationPayload): void {
    const value = record(payload), domain = record(value.domain), types = record(value.types), message = record(value.message);
    if (value.primaryType !== "SwapIntent" || domain.name !== "AgentWallet" || domain.version !== "1" || domain.chainId !== 31337 || Object.keys(domain).some(k => !["name", "version", "chainId"].includes(k)) || Object.keys(types).some(k => !["SwapIntent", "EIP712Domain"].includes(k))) invalid("Only Mandate private-fork SwapIntent authorization is supported");
    if (!Array.isArray(types.SwapIntent) || JSON.stringify(types.SwapIntent.map(field => { const f = record(field); return [f.name, f.type]; })) !== JSON.stringify(intentFields)) invalid("Unexpected intent fields or field order");
    if (types.EIP712Domain !== undefined && JSON.stringify(stringArrayFields(types.EIP712Domain)) !== JSON.stringify([["name", "string"], ["version", "string"], ["chainId", "uint256"]])) invalid("Unexpected domain fields");
    if (Object.keys(message).length !== 7 || Object.keys(message).some(k => !intentFields.some(([name]) => name === k))) invalid("Unexpected signed message fields");
    const parsed = swapIntent(message);
    if (BigInt(parsed.amountIn) <= 0n || [parsed.amountIn, parsed.minAmountOut, parsed.nonce].some(v => BigInt(v) >= 2n ** 256n) || parsed.deadline <= Math.floor(Date.now() / 1000) || parsed.deadline > Math.floor(Date.now() / 1000) + 600) invalid("Intent amount or deadline is outside private-fork authorization bounds");
  }
  function stringArrayFields(value: unknown): unknown[] {
    if (!Array.isArray(value)) invalid("Invalid typed domain");
    return value.map(field => { const f = record(field); return [f.name, f.type]; });
  }
  return Object.freeze({
    getAddress: () => account(true),
    signAuthorization: async (payload: AuthorizationPayload): Promise<string> => {
      // Validate the exact serialized snapshot that will be sent to the wallet, before yielding.
      const serialized = JSON.stringify(payload); authorization(JSON.parse(serialized));
      const address = await account(true);
      const signature = ownershipSignature(requireString(await request("eth_signTypedData_v4", [address, serialized])));
      await account(false); return signature;
    },
    signOwnership: async (challenge: OwnershipChallenge, purpose: "login" | "funding"): Promise<string> => {
      if (!expectedOrigin) invalid("Configure the expected backend origin before signing ownership proofs");
      if (purpose !== "login" && purpose !== "funding") invalid("Unsupported ownership purpose");
      const now = Math.floor(Date.now() / 1000), proof = ownershipChallenge(challenge), site = expectedOrigin!;
      if (proof.expiresAt <= now || proof.expiresAt > now + 300 || proof.message.length > 4096) invalid("Ownership challenge is expired or has an unexpected lifetime");
      const lines = proof.message.split("\n"), find = (prefix: string) => lines.filter(line => line.startsWith(prefix));
      const uri = find("URI: "), expiry = find("Expiration Time: "), issued = find("Issued At: ");
      const resource = find("- urn:mandate:purpose:");
      const action = purpose === "login" ? "Sign in to the Mandate developer sandbox. This does not authorize a transaction or wallet spending." : "Request disposable BNB and WBNB on the private Mandate fork. This does not authorize a transaction or wallet spending.";
      identifier(proof.id);
      if (lines.length !== 15 || lines[2] !== "" || lines[3] !== action || lines[4] !== "" || lines[12] !== "Resources:" || !/^- urn:mandate:subject:[a-f0-9]{64}$/.test(lines[14]!) || lines[13] !== "- urn:mandate:purpose:" + purpose || lines[0] !== site.host + " wants you to sign in with your Ethereum account:" || lines[1]?.toLowerCase() !== proof.wallet.toLowerCase()
          || uri.length !== 1 || uri[0] !== "URI: " + site.origin || find("Version: ").join() !== "Version: 1" || find("Chain ID: ").join() !== "Chain ID: 31337"
          || resource.length !== 1 || resource[0] !== "- urn:mandate:purpose:" + purpose || find("Request ID: ").join() !== "Request ID: " + proof.id
          || find("Nonce: ").length !== 1 || !/^Nonce: [a-f0-9]{32}$/.test(find("Nonce: ")[0]!)
          || expiry.length !== 1 || Date.parse(expiry[0]!.slice(17)) !== proof.expiresAt * 1000 || issued.length !== 1
          || !Number.isFinite(Date.parse(issued[0]!.slice(11))) || Date.parse(issued[0]!.slice(11)) > now * 1000 || Date.parse(issued[0]!.slice(11)) >= proof.expiresAt * 1000 || proof.expiresAt * 1000 - Date.parse(issued[0]!.slice(11)) > 300000
          || !proof.message.includes("This does not authorize a transaction or wallet spending.")) invalid("Ownership challenge does not match the configured origin, purpose or lifetime");
      const address = await account(true);
      if (address.toLowerCase() !== proof.wallet.toLowerCase()) throw new MandateError("The ownership challenge belongs to a different wallet.", "WALLET_CHANGED");
      const encoded = "0x" + Array.from(new TextEncoder().encode(proof.message), byte => byte.toString(16).padStart(2, "0")).join("");
      const signature = ownershipSignature(requireString(await request("personal_sign", [encoded, address])));
      await account(false); return signature;
    },
  });
}
/** Adapts a wallet already supplied by your authenticated Privy integration; no Privy service is provisioned here. */
export async function createPrivyAdapter(wallet: { getEthereumProvider(): Promise<Eip1193Provider> }, options: ProviderAdapterOptions = {}): Promise<ProviderWalletAdapter> {
  if (!wallet || typeof wallet.getEthereumProvider !== "function") invalid("Supply an existing Privy Ethereum wallet");
  return createEip1193Adapter(await wallet.getEthereumProvider(), options);
}
