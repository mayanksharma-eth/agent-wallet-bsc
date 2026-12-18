package com.agentwallet;

import static com.agentwallet.TestProps.ANVIL0;
import static com.agentwallet.TestProps.ANVIL0_KEY;
import static com.agentwallet.TestProps.ONE;
import static com.agentwallet.TestProps.USDT;
import static com.agentwallet.TestProps.WBNB;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Credentials;

class IntentSignerTest {

    private final IntentSigner signer = new IntentSigner(56, Credentials.create(ANVIL0_KEY));

    private final SwapIntent intent = new SwapIntent(WBNB, USDT, ONE,
            new BigInteger("430840551576628532259"), new BigInteger("1489236167051776783"), 1797599794L, false);

    @Test
    void signThenRecoverReturnsTheWallet() throws Exception {
        assertThat(signer.recover(intent, signer.sign(intent))).isEqualTo(ANVIL0);
    }

    /** Same typed data signed with `cast wallet sign --data`: an independent EIP-712 implementation. */
    @Test
    void signatureMatchesFoundry() {
        assertThat(signer.sign(intent)).isEqualTo("0x1646b10022aaf12a01fd590f1603d381d8319293d54bbcef4372b69f83602eef"
                + "5fcabd17fa6eaa1f2b15c9b4e0aad329678592e096bb9384b09877a7a0a0fab21b");
    }

    @Test
    void anyTamperedFieldRecoversADifferentAddress() throws Exception {
        String signature = signer.sign(intent);
        var tampered = List.of(
                new SwapIntent(USDT, USDT, intent.amountIn(), intent.minAmountOut(), intent.nonce(), intent.deadline(), false),
                new SwapIntent(WBNB, WBNB, intent.amountIn(), intent.minAmountOut(), intent.nonce(), intent.deadline(), false),
                new SwapIntent(WBNB, USDT, ONE.add(ONE), intent.minAmountOut(), intent.nonce(), intent.deadline(), false),
                new SwapIntent(WBNB, USDT, intent.amountIn(), BigInteger.ZERO, intent.nonce(), intent.deadline(), false),
                new SwapIntent(WBNB, USDT, intent.amountIn(), intent.minAmountOut(), BigInteger.ONE, intent.deadline(), false),
                new SwapIntent(WBNB, USDT, intent.amountIn(), intent.minAmountOut(), intent.nonce(), intent.deadline() + 1, false),
                new SwapIntent(WBNB, USDT, intent.amountIn(), intent.minAmountOut(), intent.nonce(), intent.deadline(), true));
        for (SwapIntent t : tampered) {
            assertThat(signer.recover(t, signature)).as(t.toString()).isNotEqualTo(ANVIL0);
        }
    }
}
