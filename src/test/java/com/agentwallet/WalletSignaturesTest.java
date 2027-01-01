package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Sign;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.*;
import org.web3j.utils.Numeric;

class WalletSignaturesTest {
    Chain chain;Web3j rpc;WalletSignatures signatures;EthCall result;
    final Credentials owner=Credentials.create("0x"+"5".repeat(64));
    @BeforeEach void setup() throws Exception {
        chain=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));rpc=mock(Web3j.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(chain.web3j()).thenReturn(rpc);
        when(chain.forkBlock()).thenReturn(123L);var id=new EthChainId();id.setResult("0x7a69");when(rpc.ethChainId()).thenAnswer(c->request(id));
        result=new EthCall();result.setResult("0x1626ba7e"+"0".repeat(56));when(rpc.ethCall(any(),any())).thenAnswer(c->request(result));
        signatures=new WalletSignatures(chain,new IntentSigner(31337,owner));
    }
    @SuppressWarnings({"rawtypes","unchecked"}) Request request(Response response) throws Exception {
        Request request=mock(Request.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(request.send()).thenReturn(response);return request;
    }
    @Test void eoaProofIsBoundToWalletAndExactMessage() {
        when(chain.code(anyString())).thenReturn("0x");
        var signed=Sign.signPrefixedMessage("purpose and domain".getBytes(java.nio.charset.StandardCharsets.UTF_8),owner.getEcKeyPair());
        String proof=Numeric.toHexString(signed.getR())+Numeric.toHexStringNoPrefix(signed.getS())+Numeric.toHexStringNoPrefix(signed.getV());
        assertThat(signatures.personal(owner.getAddress(),"purpose and domain",proof)).isTrue();
        assertThat(signatures.personal(owner.getAddress(),"another purpose",proof)).isFalse();
        assertThat(signatures.personal(TestProps.ANVIL0,"purpose and domain",proof)).isFalse();
        verifyNoInteractions(rpc);
    }
    @Test void contractUsesExactModernMagicAndSupportsStandardEmptyProof() {
        when(chain.code(anyString())).thenReturn("0x01");
        assertThat(signatures.hash(owner.getAddress(),new byte[32],"0x")).isTrue();
        result.setResult("0xffffffff"+"0".repeat(56));assertThat(signatures.hash(owner.getAddress(),new byte[32],"0x")).isFalse();
        result.setResult("0x1626ba7e");assertThat(signatures.hash(owner.getAddress(),new byte[32],"0x")).isFalse();
        result.setError(new Response.Error(3,"execution reverted"));assertThat(signatures.hash(owner.getAddress(),new byte[32],"0x")).isFalse();
    }
    @Test void unavailableCodeWrongForkAndOversizedProofFailClosed() {
        when(chain.code(anyString())).thenReturn(null);
        assertThatThrownBy(()->signatures.hash(owner.getAddress(),new byte[32],"0x")).isInstanceOf(DeveloperApiException.class);
        when(chain.code(anyString())).thenReturn("0x01");when(chain.forkBlock()).thenReturn(0L);
        assertThatThrownBy(()->signatures.hash(owner.getAddress(),new byte[32],"0x")).isInstanceOf(DeveloperApiException.class);
        assertThat(signatures.hash(owner.getAddress(),new byte[32],"0x"+"00".repeat(16385))).isFalse();
    }
}
