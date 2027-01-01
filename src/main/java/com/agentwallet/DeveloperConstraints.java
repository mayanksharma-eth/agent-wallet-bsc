package com.agentwallet;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Optional application constraints, separate from the stable three-field policy configuration. */
public record DeveloperConstraints(Map<String,String> dailyTokenCap, List<String> allowedOutputTokens,
                                   List<String> allowedProtocols,String maxTradeUSD,String dailyLimitUSD) {
    public DeveloperConstraints {
        dailyTokenCap = dailyTokenCap == null ? Map.of() : Map.copyOf(dailyTokenCap);
        allowedOutputTokens = allowedOutputTokens == null ? null : List.copyOf(allowedOutputTokens);
        allowedProtocols = allowedProtocols == null ? null : List.copyOf(allowedProtocols);
    }
    public DeveloperConstraints(Map<String,String> dailyTokenCap,List<String> allowedOutputTokens,List<String> allowedProtocols) {
        this(dailyTokenCap,allowedOutputTokens,allowedProtocols,null,null);
    }
    boolean usdLimited() {return maxTradeUSD!=null || dailyLimitUSD!=null;}
    static BigInteger usdMicro(String value) {return new java.math.BigDecimal(value).movePointRight(6).toBigIntegerExact();}
    static DeveloperConstraints unrestricted() { return new DeveloperConstraints(Map.of(),null,null); }
    List<String> check(WalletProperties props, String tokenIn, String tokenOut, BigInteger amount) {
        var reasons = new java.util.ArrayList<String>();
        String out=props.symbol(tokenOut);
        if(allowedOutputTokens!=null && !allowedOutputTokens.contains(out)) reasons.add("Output token is excluded by allowedOutputTokens.");
        if(allowedProtocols!=null && SwapIntent.NATIVE.equalsIgnoreCase(tokenIn) && !allowedProtocols.contains("WBNB.deposit"))
            reasons.add("Wrapping is excluded by allowedProtocols; allow WBNB.deposit to wrap.");
        return reasons;
    }
}
