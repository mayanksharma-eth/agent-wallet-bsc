import { Mandate, type WalletAdapter } from "../dist/index.js";

/** Embed in an existing TypeScript agent with its own connected signer. */
export async function policyControlledSwap(mandate: Mandate, wallet: WalletAdapter) {
  const capabilities = await mandate.capabilities();
  const policy = await mandate.policies.create({ maxSlippageBps: 30, perTradeCap: { WBNB: "1" }, routing: capabilities.routing });
  const request = { action: "swap" as const, tokenIn: "WBNB", tokenOut: "USDT", amount: "0.01", slippageBps: 30 };
  const decision = await mandate.policies.evaluate({ policyId: policy.id, intent: request });
  if (!decision.allowed) return decision;
  const intent = await mandate.intents.create({ policyId: policy.id, wallet: await wallet.getAddress(), intent: request });
  const simulation = await mandate.intents.simulate(intent.id);
  if (simulation.reasons.length || simulation.received === null) throw new Error(simulation.reasons.join("; ") || "Simulation failed");
  const authorization = await mandate.intents.prepareAuthorization(intent.id);
  // The wallet's owner reviews the exact token amounts and minimum before signing.
  const signature = await wallet.signAuthorization(authorization.typedData);
  await mandate.intents.submitAuthorization(intent.id, signature);
  const execution = await mandate.intents.execute(intent.id);
  if (["UNKNOWN", "EXECUTING"].includes(execution.status)) throw new Error(`Inspect intent ${intent.id}; settlement is unknown and must not be retried.`);
  return mandate.executions.receipt(intent.id);
}
