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

    private final IntentSigner signer = new IntentSigner(31337, Credentials.create(ANVIL0_KEY));

    private final SwapIntent intent = new SwapIntent(WBNB, USDT, ONE,
            new BigInteger("430840551576628532259"), new BigInteger("1489236167051776783"), 1797599794L, false);

    @Test
    void signThenRecoverReturnsTheWallet() throws Exception {
        assertThat(signer.recover(intent, signer.sign(intent))).isEqualTo(ANVIL0);
    }

    /** Same typed data (chain 31337) signed with `cast wallet sign --data`: an independent EIP-712 implementation. */
    @Test
    void signatureMatchesFoundry() {
        assertThat(signer.sign(intent)).isEqualTo("0x9d44204250bb986911a7bb74d134e230129bb672b6aee23c93c907e309faaff3"
                + "73f0a7ce677a88d702f70abddfe6a8e7e7b99fa53cc894fff927c1ec189234151c");
    }

    /**
     * A stop-loss as a Permit2 PermitWitnessTransferFrom with the Order witness, signed the same way with cast:
     * the typed data Permit2 verifies when a solver fills it.
     */
    @Test
    void orderSignatureMatchesFoundry() {
        var order = new Order(ANVIL0, WBNB, ONE, BigInteger.valueOf(1234567), 1797699881L, Order.Type.STOP_LOSS, USDT,
                new BigInteger("428000000000000000000"), "0x172fcD41E0913e95784454622d1c3724f546f849",
                new BigInteger("441657523451238738775"), Order.Direction.BELOW);
        assertThat(signer.signOrder(order, "0x1111111111111111111111111111111111111111")).isEqualTo(
                "0xf9959069059356c1d789fb21a8f5904caee1a6938a98bd81d9ce4c99042960354e2e4ff9bac3d7f4381e2a0d441f208db705d40af"
                        + "165072c2a49e0a4d18364861b");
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
    @Test void externalOrderRecoveryChecksThePermit2WitnessAndExactSettlement() throws Exception {
        var order=new Order(ANVIL0,WBNB,ONE,BigInteger.valueOf(1234567),1797699881L,Order.Type.STOP_LOSS,USDT,
                new BigInteger("428000000000000000000"),"0x172fcD41E0913e95784454622d1c3724f546f849",new BigInteger("441657523451238738775"),Order.Direction.BELOW);
        String signature="0xf9959069059356c1d789fb21a8f5904caee1a6938a98bd81d9ce4c99042960354e2e4ff9bac3d7f4381e2a0d441f208db705d40af165072c2a49e0a4d18364861b";
        assertThat(signer.recoverOrder(order,"0x1111111111111111111111111111111111111111",signature)).isEqualTo(ANVIL0);
        assertThat(signer.recoverOrder(order,"0x2222222222222222222222222222222222222222",signature)).isNotEqualTo(ANVIL0);
    }

}
