package com.agentwallet;

import static com.agentwallet.TestProps.ANVIL0;
import static com.agentwallet.TestProps.ANVIL0_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentwallet.WalletService.SignedIntent;
import com.agentwallet.WalletService.SwapDraft;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.web3j.crypto.Credentials;

/** The agent drafts a swap; only the user's sign call signs it, once. A wrap needs no quote, so no chain is needed here. */
class SwapDraftTest {

    private static final String VISITOR_KEY = "0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d";   // Anvil account #1
    private static final String VISITOR = "0x70997970C51812dc3A010C7d01b50e0d17dc79C8";

    private final Chain chain = new Chain(null, null, Credentials.create(ANVIL0_KEY), TestProps.props());
    private final IntentSigner signer = new IntentSigner(31337, Credentials.create(ANVIL0_KEY));
    private final WalletService wallet = new WalletService(TestProps.props(), chain, null, signer, new PolicyEngine(TestProps.props()), null);

    @Test
    void theAgentsToolDraftsWithoutASignatureAndTheUserSignsItOnce() throws Exception {
        var result = new WalletTools(wallet, null, null, null).wrapBnb("1.5", new ToolContext(Map.of("mcp", true)));
        assertThat(new ObjectMapper().writeValueAsString(result)).doesNotContainIgnoringCase("signature");

        SwapDraft d = (SwapDraft) result.get("draft");
        assertThat(d.id()).isEqualTo(d.intent().nonce().toString());
        assertThat(d.minOut()).isEqualTo("1.5 WBNB");

        SignedIntent signed = wallet.sign(d.id());
        assertThat(signed.intent()).isEqualTo(d.intent());
        assertThat(signer.recover(signed.intent(), signed.signature())).isEqualToIgnoringCase(ANVIL0);
        assertThatThrownBy(() -> wallet.sign(d.id())).hasMessageContaining("no unsigned swap draft");
        assertThatThrownBy(() -> wallet.sign("123")).hasMessageContaining("no unsigned swap draft");
    }

    /** A connected wallet's draft is for that wallet alone: the server's key must never sign it. */
    @Test
    void theServerNeverSignsAConnectedWalletsDraft() {
        SwapDraft d = wallet.draftIntent("BNB", "WBNB", "1", 0, null, false, VISITOR);
        assertThat(d.wallet()).isEqualTo(VISITOR);
        assertThatThrownBy(() -> wallet.sign(d.id())).hasMessageContaining("only that wallet can sign it");
        assertThatThrownBy(() -> wallet.draftIntent("BNB", "WBNB", "1", 0, null, false, "0x123")).hasMessageContaining("not an address");
    }

    /** Naming someone's address is not enough: the signature must recover to the wallet the swap would run as. */
    @Test
    void onlyTheNamedWalletsOwnSignatureRunsItsSwap() {
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(db);
        var store = new Store(JdbcClient.create(db));
        var service = new WalletService(TestProps.props(), chain, null, signer, new PolicyEngine(TestProps.props()), store);
        var intent = service.draftIntent("BNB", "WBNB", "5", 0, null, false, VISITOR).intent();   // over the 2 BNB cap, so it stops at the policy

        var forged = service.execute(intent, signer.sign(intent), VISITOR);   // signed by the server's key, not the visitor's
        assertThat(forged.reasons()).contains("signature does not match", VISITOR);
        var own = service.execute(intent, new IntentSigner(31337, Credentials.create(VISITOR_KEY)).sign(intent), VISITOR);
        assertThat(own.reasons()).startsWith("amountIn 5 BNB exceeds the per-trade cap");
        assertThat(store.trades(VISITOR, 5)).hasSize(2);
        assertThat(store.trades(ANVIL0, 5)).isEmpty();
    }
}
