package com.agentwallet;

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
        return new WalletProperties("http://127.0.0.1:8545", 56, ANVIL0_KEY,
                new WalletProperties.Pancake("0x10ED43C718714eb63d5aA57B78B54704E256024E",
                        "0xB048Bbc1Ee6b733FFfCFb9e9CeF7375518e25997", "0x1b81D678ffb9C0263b24A97847620C99d213eB14",
                        List.of(100, 500, 2500, 10000)),
                Map.of("WBNB", new WalletProperties.Token(WBNB, 18), "USDT", new WalletProperties.Token(USDT, 18)),
                new WalletProperties.Policy(100, Map.of("WBNB", new BigDecimal("2"), "USDT", new BigDecimal("1000"))));
    }

    private TestProps() {}
}
