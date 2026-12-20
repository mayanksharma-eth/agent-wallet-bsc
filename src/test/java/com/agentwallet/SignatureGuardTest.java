package com.agentwallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentwallet.SignatureGuard.Risk;
import com.agentwallet.SignatureGuard.Verdict;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class SignatureGuardTest {

    private final SignatureGuard guard = new SignatureGuard(TestProps.props());

    @Test
    void permit2DrainerIsHigh() throws Exception {
        Verdict v = guard.check(Files.readString(Path.of("demo/permit2-drainer.json")));
        assertThat(v.risk()).isEqualTo(Risk.HIGH);
        assertThat(v.reasons()).anyMatch(r -> r.startsWith("unlimited amount"))
                .anyMatch(r -> r.contains("is not one of the wallet's DEX routers"));
    }

    @Test
    void ownSwapIntentIsLow() {
        String swapIntent = """
                {"types": {"EIP712Domain": [{"name":"name","type":"string"},{"name":"version","type":"string"},
                                            {"name":"chainId","type":"uint256"}],
                           "SwapIntent": [{"name":"tokenIn","type":"address"},{"name":"tokenOut","type":"address"},
                                          {"name":"amountIn","type":"uint256"},{"name":"minAmountOut","type":"uint256"},
                                          {"name":"nonce","type":"uint256"},{"name":"deadline","type":"uint256"}]},
                 "primaryType": "SwapIntent",
                 "domain": {"name": "AgentWallet", "version": "1", "chainId": 31337},
                 "message": {"tokenIn": "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c",
                             "tokenOut": "0x55d398326f99059fF775485246999027B3197955",
                             "amountIn": "1000000000000000000", "minAmountOut": "430840551576628532259",
                             "nonce": "1489236167051776783", "deadline": 1797599794}}""";
        assertThat(guard.check(swapIntent).risk()).isEqualTo(Risk.LOW);
    }
}
