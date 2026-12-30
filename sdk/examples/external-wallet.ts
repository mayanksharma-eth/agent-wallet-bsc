import type { AuthorizationPayload, WalletAdapter } from "../dist/index.js";

export interface Provider { request(args: { method: string; params?: unknown[] }): Promise<unknown> }
/** Use a wallet the user has already connected. Never receives or stores its private key. */
export class ExternalWallet implements WalletAdapter {
  private readonly provider: Provider;
  constructor(provider: Provider) { this.provider = provider; }
  async getAddress(): Promise<string> {
    const accounts = await this.provider.request({ method: "eth_accounts" });
    if (!Array.isArray(accounts) || typeof accounts[0] !== "string") throw new Error("Connect your wallet explicitly before running this example.");
    return accounts[0];
  }
  async signAuthorization(payload: AuthorizationPayload): Promise<string> {
    const chain = await this.provider.request({ method: "eth_chainId" });
    if (chain !== "0x7a69" || payload.domain.chainId !== 31337) throw new Error("Select the local sandbox chain 31337 before signing.");
    const address = await this.getAddress();
    const signature = await this.provider.request({ method: "eth_signTypedData_v4", params: [address, JSON.stringify(payload)] });
    if (typeof signature !== "string") throw new Error("The wallet did not return a signature.");
    return signature;
  }
}
