package com.agentwallet;

import java.math.BigInteger;
import java.util.List;
import org.springframework.stereotype.Service;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.crypto.Sign;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.utils.Numeric;

/** Standard EOA or ERC-1271 ownership verification. Contract proofs do not grant transaction authority. */
@Service
class WalletSignatures {
    private final Chain chain;
    private final IntentSigner signer;
    WalletSignatures(Chain chain,IntentSigner signer){this.chain=chain;this.signer=signer;}
    boolean personal(String wallet,String message,String signature){return hash(wallet,Sign.getEthereumMessageHash(message.getBytes(java.nio.charset.StandardCharsets.UTF_8)),signature);}
    boolean hash(String wallet,byte[] digest,String signature) {
        if(digest==null||digest.length!=32||signature==null||!signature.matches("0x(?:[0-9a-fA-F]{2}){0,16384}"))return false;
        try {
            String code=chain.code(wallet);if(code==null)throw new IllegalStateException();
            if(code.equals("0x"))return signature.matches("0x[0-9a-fA-F]{130}")&&signer.recoverHash(digest,signature).equalsIgnoreCase(wallet);
            if(!BigInteger.valueOf(31337).equals(chain.web3j().ethChainId().send().getChainId())||chain.forkBlock()<=0)
                throw new DeveloperApiException(503,"FORK_REQUIRED","Contract ownership verification requires the private fork.");
            String data=FunctionEncoder.encode(new Function("isValidSignature",List.of(new Bytes32(digest),new DynamicBytes(Numeric.hexStringToByteArray(signature))),List.of()));
            var call=new Transaction(null,null,null,BigInteger.valueOf(500000),wallet,BigInteger.ZERO,data);
            var response=chain.web3j().ethCall(call,DefaultBlockParameterName.LATEST).send();
            return !response.hasError()&&!response.isReverted()&&response.getValue()!=null&&response.getValue().matches("(?i)0x1626ba7e0{56}");
        } catch(DeveloperApiException e){throw e;}
        catch(java.security.SignatureException invalid){return false;}
        catch(Exception unavailable){throw new DeveloperApiException(503,"WALLET_VERIFICATION_UNAVAILABLE","Wallet signature verification is unavailable.");}
    }
}
