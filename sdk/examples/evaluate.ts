import { Mandate } from "../dist/index.js";

const env = (globalThis as typeof globalThis & { process: { env: Record<string, string | undefined> } }).process.env;
const mandate = new Mandate({ environment: "sandbox", apiKey: env.MANDATE_API_KEY, baseUrl: env.MANDATE_BASE_URL ?? "http://localhost:8080" });
const capabilities = await mandate.capabilities();
const policy = await mandate.policies.create({ maxSlippageBps: 30, perTradeCap: { WBNB: "1" }, routing: capabilities.routing });
const decision = await mandate.policies.evaluate({ policyId: policy.id, intent: { action: "swap", tokenIn: "WBNB", tokenOut: "USDT", amount: "2", slippageBps: 30 } });
console.log(decision); // Actual backend decision, without signing or executing.
