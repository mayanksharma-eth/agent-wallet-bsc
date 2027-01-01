package com.agentwallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.*;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.http.HttpService;

/** Read-only BSC oracle observations. No signer, wallet or transaction submission capability is used. */
@Component
public class UsdValuation implements AutoCloseable {
    record Feed(String symbol,String address,String description,int decimals,int maxAgeSeconds,String maximumAnswerExclusive) {}
    record Price(String feed,String description,String answer,int decimals,String roundId,long updatedAt,
                 long observedAt,String blockNumber,String blockHash,long blockTimestamp,int maxAgeSeconds) {}
    record Quote(String token,String amountRaw,String usdMicro,Price price,long sourceChainId) {}
    private final WalletProperties props;
    private final Web3j rpc;
    private final Map<String,Feed> feeds;
    private final Map<String,Price> cache=new java.util.HashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    public UsdValuation(WalletProperties props,ObjectMapper json,
                        @Value("${mandate.usd-rpc-url:}") String endpoint,
                        @Value("${mandate.usd-feeds:}") String configuration) throws Exception {
        this.props=props;
        var mapped=new LinkedHashMap<String,Feed>();boolean defaults=configuration.isBlank();
        for(var feed:json.readValue(configuration.isBlank()?defaultFeeds():configuration,Feed[].class)) {
            String symbol="BNB".equalsIgnoreCase(feed.symbol())?"BNB":props.symbol(feed.symbol());
            if(defaults && symbol==null) continue;
            if(symbol==null || !symbol.equals(feed.symbol()) || !feed.address().matches("0x[0-9a-fA-F]{40}")
                    || new BigInteger(feed.address().substring(2),16).signum()==0 || feed.description()==null
                    || !feed.description().endsWith(" / USD") || feed.decimals()<0 || feed.decimals()>18
                    || feed.maxAgeSeconds()<1 || feed.maxAgeSeconds()>3600
                    || (feed.maximumAnswerExclusive()!=null && (!feed.maximumAnswerExclusive().matches("[1-9][0-9]{0,77}") || new BigInteger(feed.maximumAnswerExclusive()).bitLength()>256))
                    || mapped.putIfAbsent(symbol,feed)!=null)
                throw new IllegalArgumentException("Invalid or duplicate USD feed configuration.");
        }
        this.feeds=Map.copyOf(mapped);
        if(endpoint.isBlank()) { rpc=null; return; }
        var uri=java.net.URI.create(endpoint);
        if(uri.getHost()==null || uri.getUserInfo()!=null || uri.getRawFragment()!=null
                || !("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && List.of("localhost","127.0.0.1").contains(uri.getHost()))))
            throw new IllegalArgumentException("USD RPC must be HTTPS or loopback HTTP.");
        var http=new okhttp3.OkHttpClient.Builder().callTimeout(java.time.Duration.ofSeconds(5)).build();
        rpc=Web3j.build(new HttpService(endpoint,http,false));
    }
    private static String defaultFeeds() throws java.io.IOException {
        try(var input=new org.springframework.core.io.ClassPathResource("usd-feeds.json").getInputStream()) {
            return new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        }
    }
    // Injectable established RPC client for deterministic malformed/stale/wrong-chain tests.
    UsdValuation(WalletProperties props,Web3j rpc,Map<String,Feed> feeds) {this.props=props;this.rpc=rpc;this.feeds=Map.copyOf(feeds);}
    boolean configured() {return rpc!=null && !feeds.isEmpty();}
    List<String> tokens() {return feeds.keySet().stream().sorted().toList();}
    private static DeveloperApiException unavailable() {
        return new DeveloperApiException(503,"USD_PRICE_UNAVAILABLE","A fresh validated USD price is unavailable; USD-constrained execution is blocked.");
    }
    Quote quote(String token,BigInteger amount) {
        Feed feed=feeds.get(token);
        if(rpc==null || feed==null || amount.signum()<0) throw unavailable();
        try {
            Price price=price(feed);int decimals="BNB".equals(token)?18:props.token(token).decimals();
            BigInteger numerator=amount.multiply(new BigInteger(price.answer())).multiply(BigInteger.TEN.pow(6));
            BigInteger denominator=BigInteger.TEN.pow(decimals+price.decimals());
            BigInteger micro=numerator.add(denominator).subtract(BigInteger.ONE).divide(denominator);
            return new Quote(token,amount.toString(),micro.toString(),price,56);
        } catch(DeveloperApiException e) {throw e;} catch(Exception e) {throw unavailable();}
    }
    static boolean fresh(Quote quote) {
        if(quote==null || quote.sourceChainId()!=56) return false;
        long now=Instant.now().getEpochSecond();Price p=quote.price();
        return p!=null && p.observedAt()<=now && now-p.observedAt()<=10 && p.updatedAt()>0 && p.updatedAt()<=now
                && now-p.updatedAt()<=p.maxAgeSeconds() && p.blockTimestamp()<=now+5 && now-p.blockTimestamp()<=30;
    }
    private synchronized Price price(Feed feed) throws Exception {
        long now=Instant.now().getEpochSecond();Price previous=cache.get(feed.address());
        if(previous!=null && previous.description().equals(feed.description()) && previous.decimals()==feed.decimals()
                && previous.maxAgeSeconds()==feed.maxAgeSeconds() && (feed.maximumAnswerExclusive()==null || new BigInteger(previous.answer()).compareTo(new BigInteger(feed.maximumAnswerExclusive()))<0) && fresh(new Quote("","0","0",previous,56))) return previous;
        if(!BigInteger.valueOf(56).equals(rpc.ethChainId().send().getChainId())) throw unavailable();
        var block=rpc.ethGetBlockByNumber(DefaultBlockParameterName.LATEST,false).send().getBlock();
        if(block==null || block.getHash()==null || !block.getHash().matches("0x[0-9a-fA-F]{64}")) throw unavailable();
        long timestamp=block.getTimestamp().longValueExact();
        if(timestamp>now+5 || now-timestamp>30) throw unavailable();
        var at=DefaultBlockParameter.valueOf(block.getNumber());
        String description=(String)call(feed.address(),new Function("description",List.of(),List.of(new TypeReference<Utf8String>(){})),at).getFirst().getValue();
        int decimals=((BigInteger)call(feed.address(),new Function("decimals",List.of(),List.of(new TypeReference<Uint8>(){})),at).getFirst().getValue()).intValueExact();
        if(!feed.description().equals(description) || decimals!=feed.decimals()) throw unavailable();
        var round=call(feed.address(),new Function("latestRoundData",List.of(),List.of(new TypeReference<Uint80>(){},new TypeReference<Int256>(){},new TypeReference<Uint256>(){},new TypeReference<Uint256>(){},new TypeReference<Uint80>(){})),at);
        BigInteger id=(BigInteger)round.get(0).getValue(),answer=(BigInteger)round.get(1).getValue(),answered=(BigInteger)round.get(4).getValue();
        long started=((BigInteger)round.get(2).getValue()).longValueExact(),updated=((BigInteger)round.get(3).getValue()).longValueExact();
        if(id.signum()<=0 || answer.signum()<=0 || (feed.maximumAnswerExclusive()!=null && answer.compareTo(new BigInteger(feed.maximumAnswerExclusive()))>=0) || answered.compareTo(id)<0 || started<=0 || started>updated
                || updated>timestamp || updated>now || now-updated>feed.maxAgeSeconds()) throw unavailable();
        Price value=new Price(feed.address(),description,answer.toString(),decimals,id.toString(),updated,now,block.getNumber().toString(),block.getHash(),timestamp,feed.maxAgeSeconds());
        if(!fresh(new Quote("","0","0",value,56))) throw unavailable();
        cache.put(feed.address(),value);return value;
    }
    private List<Type> call(String address,Function function,DefaultBlockParameter at) throws Exception {
        var response=rpc.ethCall(Transaction.createEthCallTransaction(null,address,FunctionEncoder.encode(function)),at).send();
        if(response.hasError() || response.isReverted() || response.getValue()==null) throw unavailable();
        var result=FunctionReturnDecoder.decode(response.getValue(),function.getOutputParameters());
        if(result.size()!=function.getOutputParameters().size()) throw unavailable();
        return result;
    }
    @Override @jakarta.annotation.PreDestroy public void close() {if(rpc!=null) rpc.shutdown();}
}
