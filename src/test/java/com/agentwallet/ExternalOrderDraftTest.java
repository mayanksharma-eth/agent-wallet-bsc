package com.agentwallet;

import static com.agentwallet.TestProps.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Uint128;
import org.web3j.abi.datatypes.generated.Uint256;

class ExternalOrderDraftTest {
    static final String WALLET="0x1111111111111111111111111111111111111111";
    Chain chain;Store store;IntentSigner signer;Orders orders;
    @BeforeEach void setup() throws Exception {
        chain=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        store=mock(Store.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        signer=mock(IntentSigner.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(chain.wallet()).thenReturn(ANVIL0);when(chain.code(anyString())).thenReturn("0x01");when(chain.code(WALLET)).thenReturn("0x");when(chain.time()).thenAnswer(c->DeveloperStore.now());
        when(chain.call(anyString(),any())).thenAnswer(c->{
            Function f=c.getArgument(1);
            return switch(f.getName()) {
                case "token0" -> Optional.of(List.of(new Address(WBNB)));
                case "token1" -> Optional.of(List.of(new Address(USDT)));
                case "liquidity" -> Optional.of(List.of(new Uint128(ONE)));
                case "twapPrice" -> Optional.of(List.of(new Uint256(ONE.multiply(java.math.BigInteger.valueOf(500)))));
                case "balanceOf" -> Optional.of(List.of(new Uint256(ONE.multiply(java.math.BigInteger.TEN))));
                default -> Optional.empty();
            };
        });
        orders=new Orders(props(),chain,signer,new PolicyEngine(props()),store);
    }
    Orders.OrderRequest request(String trigger) {return new Orders.OrderRequest("LIMIT","WBNB","USDT","1","WBNB","rises",trigger,null,50,1);}
    @Test void externalDraftUsesTheNamedWalletAndBoundedDeadlineWithoutSigningOrPersistingIt() throws Exception {
        long deadline=DeveloperStore.now()+1200;
        var prepared=orders.prepareExternal(request("501"),WALLET,false,deadline);
        assertThat(prepared.order().signer()).isEqualTo(WALLET);assertThat(prepared.order().deadline()).isEqualTo(deadline);
        assertThat(prepared.order().triggerPrice()).isEqualTo(ONE.multiply(java.math.BigInteger.valueOf(501)));
        verifyNoInteractions(signer,store);verify(chain,never()).send(anyString(),anyString());verify(chain,never()).send(anyString(),anyString(),any());
    }
    @Test void marketableTriggersRequireExplicitConsentAndInternalOrContractWalletsAreRejected() throws Exception {
        long deadline=DeveloperStore.now()+1200;
        assertThatThrownBy(()->orders.prepareExternal(request("499"),WALLET,false,deadline)).hasMessageContaining("already met");
        assertThat(orders.prepareExternal(request("499"),WALLET,true,deadline).order().signer()).isEqualTo(WALLET);
        assertThatThrownBy(()->orders.prepareExternal(request("501"),ANVIL0,false,deadline)).hasMessageContaining("shared demo and solver");
        when(chain.code(WALLET)).thenReturn("0xef0100"+"a".repeat(40));
        assertThatThrownBy(()->orders.prepareExternal(request("501"),WALLET,false,deadline)).hasMessageContaining("EOA without delegated");
        verifyNoInteractions(signer,store);verify(chain,never()).send(anyString(),anyString());
    }
    @Test void unavailableOracleDoesNotHideOtherVerifiedPoolsOrReturnPartialPrices() throws Exception {
        var p=props();var config=p.orders();String missing="0x2222222222222222222222222222222222222222";
        var twoPools=new WalletProperties(p.rpcUrl(),p.chainId(),p.privateKey(),p.dexes(),p.tokens(),p.policy(),
                new WalletProperties.Orders(config.settlementRpcUrl(),config.solverKey(),config.stopLossTwapSeconds(),config.stopLossSlippageBps(),config.maxStopLossSlippageBps(),List.of(config.oraclePools().getFirst(),missing)));
        when(chain.call(eq(missing),any())).thenThrow(new java.io.UncheckedIOException(new java.io.IOException("unavailable historical state")));
        var result=new Orders(twoPools,chain,signer,new PolicyEngine(twoPools),store).exactOracles();
        assertThat(result.getFirst().get("available")).isEqualTo(true);
        assertThat(result.getFirst()).containsKeys("prices","liquidityRaw");
        assertThat(result.getLast().get("available")).isEqualTo(false);
        assertThat(result.getLast()).doesNotContainKeys("prices","liquidityRaw");
        verifyNoInteractions(signer,store);
    }
}
