import { Mandate, createEip1193Adapter, createPrivyAdapter, type Eip1193Provider } from '../src/index.js';

/** Call from an explicit user action after importing and funding a private-fork session. */
export async function executeWithProvider(provider: Eip1193Provider, guest: Mandate, policyId: string) {
  const adapter = createEip1193Adapter(provider, { origin: 'https://demo.mandate.fund' });
  const wallet = await adapter.getAddress();
  const created = await guest.intents.create({ policyId, wallet, intent: {
    action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.001', slippageBps: 100,
  } });
  const simulated = await guest.intents.simulate(created.id);
  if (simulated.received === null || simulated.reasons.length) throw new Error('Review the rejected simulation.');
  const prepared = await guest.intents.prepareAuthorization(created.id);
  // The supplied wallet displays its own signature review. This function cannot sign on its own.
  await guest.intents.submitAuthorization(created.id, await adapter.signAuthorization(prepared.typedData));
  return guest.intents.execute(created.id); // Once; retrieve status if the result is uncertain.
}

/** Your existing Privy integration supplies this wallet; no Privy account is created by the SDK. */
export async function ownershipWithPrivy(wallet: { getEthereumProvider(): Promise<Eip1193Provider> }, client: Mandate) {
  const adapter = await createPrivyAdapter(wallet, { origin: 'https://demo.mandate.fund' });
  const address = await adapter.getAddress();
  const challenge = await client.auth.challenge(address);
  return client.auth.verify(challenge.id, await adapter.signOwnership(challenge, 'login'));
}
