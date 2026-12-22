package com.agentwallet;

import static com.agentwallet.TestProps.ANVIL0;
import static com.agentwallet.TestProps.ANVIL0_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentwallet.WalletService.SignedIntent;
import com.agentwallet.WalletService.SwapDraft;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Credentials;

/** The agent drafts a swap; only the user's sign call signs it, once. A wrap needs no quote, so no chain is needed here. */
class SwapDraftTest {

    private final IntentSigner signer = new IntentSigner(31337, Credentials.create(ANVIL0_KEY));
    private final WalletService wallet = new WalletService(TestProps.props(), null, null, signer, new PolicyEngine(TestProps.props()), null);

    @Test
    void theAgentsToolDraftsWithoutASignatureAndTheUserSignsItOnce() throws Exception {
        var result = new WalletTools(wallet, null, null, null).wrapBnb("1.5");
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
}
