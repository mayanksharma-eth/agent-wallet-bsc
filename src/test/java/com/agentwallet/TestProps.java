package com.agentwallet;

import com.agentwallet.WalletProperties.Dex;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** application.yml values, without Spring or a network. */
final class TestProps {

    static final String ANVIL0_KEY = "0xac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80";
    static final String ANVIL0 = "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266";
    static final String WBNB = "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c";
    static final String USDT = "0x55d398326f99059fF775485246999027B3197955";
    static final BigInteger ONE = BigInteger.TEN.pow(18);

    static WalletProperties props() {
        return new WalletProperties("http://127.0.0.1:8545", 31337, ANVIL0_KEY,
                List.of(new Dex("PancakeSwap V3", Dex.Kind.V3, "0x1b81D678ffb9C0263b24A97847620C99d213eB14",
                                "0xB048Bbc1Ee6b733FFfCFb9e9CeF7375518e25997", List.of(100, 500, 2500, 10000)),
                        new Dex("PancakeSwap V2", Dex.Kind.V2, "0x10ED43C718714eb63d5aA57B78B54704E256024E", null, null),
                        new Dex("Uniswap V3", Dex.Kind.V3_ROUTER02, "0xB971eF87ede563556b2ED4b1C0b0019111Dd85d2",
                                "0x78D78E420Da98ad378D7799bE8f4AF69033EB077", List.of(100, 500, 3000, 10000)),
                        new Dex("Uniswap V2", Dex.Kind.V2, "0x4752ba5DBc23f44D87826276BF6Fd6b1C372aD24", null, null)),
                Map.of("WBNB", new WalletProperties.Token(WBNB, 18), "USDT", new WalletProperties.Token(USDT, 18)),
                new WalletProperties.Policy(100, Map.of("BNB", new BigDecimal("2"), "WBNB", new BigDecimal("2"),
                        "USDT", new BigDecimal("1000")), "best"),
                new WalletProperties.Orders("http://127.0.0.1:8545", ANVIL0_KEY, 600, 300, 1000,
                        List.of("0x172fcD41E0913e95784454622d1c3724f546f849")));
    }

    private TestProps() {}
}
