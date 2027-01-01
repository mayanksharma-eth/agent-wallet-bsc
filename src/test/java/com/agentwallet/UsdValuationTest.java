package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.*;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.*;

class UsdValuationTest {
    Web3j rpc;
    long now,updated,started,blockTime;
    int decimals=8,chain=56;
    BigInteger answer=BigInteger.valueOf(99912345),round=BigInteger.TEN,answered=BigInteger.TEN;
    String description="USDT / USD";boolean malformed;
    static final String FEED="0xB97Ad0E74fa7d920791E90258A6E2085088b4320";
    @BeforeEach void setup() throws Exception {
        now=Instant.now().getEpochSecond();updated=now-1;started=updated;blockTime=now;
        rpc=mock(Web3j.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(rpc.ethChainId()).thenAnswer(c->{var r=new EthChainId();r.setResult("0x"+Integer.toHexString(chain));return request(r);});
        when(rpc.ethGetBlockByNumber(any(),eq(false))).thenAnswer(c->{var b=new EthBlock.Block();b.setNumber("0x64");b.setHash("0x"+"a".repeat(64));b.setTimestamp("0x"+Long.toHexString(blockTime));var r=new EthBlock();r.setResult(b);return request(r);});
        when(rpc.ethCall(any(),any())).thenAnswer(c->{
            var tx=c.<org.web3j.protocol.core.methods.request.Transaction>getArgument(0);var response=new EthCall();
            String encoded=switch(tx.getData().substring(0,10)) {
                case "0x313ce567" -> FunctionEncoder.encodeConstructor(List.of(new Uint8(decimals)));
                case "0x7284e416" -> FunctionEncoder.encodeConstructor(List.of(new Utf8String(description)));
                case "0xfeaf968c" -> malformed?"0x":FunctionEncoder.encodeConstructor(List.of(new Uint80(round),new Int256(answer),new Uint256(started),new Uint256(updated),new Uint80(answered)));
                default -> throw new AssertionError("Unexpected oracle call");
            };
            response.setResult(encoded);return request(response);
        });
    }
    @SuppressWarnings({"unchecked","rawtypes"}) <T extends Response<?>> Request<?,T> request(T value) throws Exception {
        Request request=mock(Request.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(request.send()).thenReturn(value);return request;
    }
    UsdValuation oracle() {
        return new UsdValuation(TestProps.props(),rpc,Map.of("USDT",new UsdValuation.Feed("USDT",FEED,"USDT / USD",8,1200,"105000000")));
    }
    @Test void exactOracleValuationRoundsUpWithoutAssumingAStablecoinPegAndCachesOnlyFreshObservations() throws Exception {
        var oracle=oracle();var quote=oracle.quote("USDT",TestProps.ONE);
        assertThat(quote.usdMicro()).isEqualTo("999124");assertThat(quote.sourceChainId()).isEqualTo(56);
        assertThat(quote.price().blockHash()).isEqualTo("0x"+"a".repeat(64));assertThat(UsdValuation.fresh(quote)).isTrue();
        assertThat(oracle.quote("USDT",BigInteger.ONE).usdMicro()).isEqualTo("1");verify(rpc,times(1)).ethChainId();
        assertThatThrownBy(()->oracle.quote("BUSD",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
    }
    @Test void staleFutureIncompleteAndNonpositiveRoundsFailClosed() {
        updated=now-1201;started=updated;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).hasMessageContaining("fresh validated");
        updated=now+1;started=updated;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        updated=now-1;started=updated;answer=BigInteger.ZERO;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        answer=BigInteger.valueOf(-1);assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        answer=BigInteger.valueOf(99912345);answered=BigInteger.ONE;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        answered=round;started=updated+1;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        started=updated;malformed=true;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
    }
    @Test void wrongChainMetadataBlockClockAndAnActiveStablecoinUpperBoundAreRejected() {
        chain=31337;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        chain=56;description="BNB / USD";assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        description="USDT / USD";decimals=18;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        decimals=8;blockTime=now-31;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        blockTime=now+6;assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
        blockTime=now;answer=BigInteger.valueOf(105000000);assertThatThrownBy(()->oracle().quote("USDT",TestProps.ONE)).isInstanceOf(DeveloperApiException.class);
    }
    @Test void springSelectsTheConfiguredConstructorAndAnEmptyEndpointDisablesValuation() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(WalletProperties.class,TestProps::props).withBean(com.fasterxml.jackson.databind.ObjectMapper.class,com.fasterxml.jackson.databind.ObjectMapper::new)
                .withUserConfiguration(UsdValuation.class)
                .withPropertyValues("mandate.usd-rpc-url=","mandate.usd-feeds=[{\"symbol\":\"USDT\",\"address\":\""+FEED+"\",\"description\":\"USDT / USD\",\"decimals\":8,\"maxAgeSeconds\":1200}]")
                .run(context->{assertThat(context).hasNotFailed().hasSingleBean(UsdValuation.class);assertThat(context.getBean(UsdValuation.class).configured()).isFalse();});
    }

}
