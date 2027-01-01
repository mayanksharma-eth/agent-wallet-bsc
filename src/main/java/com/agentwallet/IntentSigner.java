package com.agentwallet;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.SignatureException;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.utils.Numeric;

/**
 * EIP-712 signing and recovery for {@link SwapIntent}, and signing for {@link Order}.
 * SwapIntent domain: {name: "AgentWallet", version: "1", chainId}. Any change to any field changes the digest,
 * so the recovered signer no longer matches the wallet.
 * An Order is a Permit2 PermitWitnessTransferFrom with the Order as its witness, domain {name: "Permit2", chainId,
 * verifyingContract: Permit2}; Permit2 checks it on-chain when a solver fills the order.
 */
@Component
public class IntentSigner {

    static final String DOMAIN_TYPE = "EIP712Domain(string name,string version,uint256 chainId)";
    static final String INTENT_TYPE = "SwapIntent(address tokenIn,address tokenOut,uint256 amountIn,"
            + "uint256 minAmountOut,uint256 nonce,uint256 deadline,bool allowPartialFill)";

    /** Uniswap's Permit2: the same address on every chain, so only the chain id keeps a fork signature off mainnet. */
    static final String PERMIT2 = "0x000000000022D473030F116dDEE9F6B43aC78BA3";
    static final String ORDER_TYPE = "Order(uint8 orderType,address tokenOut,uint256 minAmountOut,address oracle,"
            + "uint256 triggerPrice,uint8 direction)";
    static final String TOKEN_PERMISSIONS_TYPE = "TokenPermissions(address token,uint256 amount)";
    static final String PERMIT_WITNESS_TYPE = "PermitWitnessTransferFrom(TokenPermissions permitted,address spender,"
            + "uint256 nonce,uint256 deadline,Order witness)" + ORDER_TYPE + TOKEN_PERMISSIONS_TYPE;

    private static final byte[] INTENT_TYPEHASH = keccak(INTENT_TYPE);

    private final ECKeyPair key;
    private final byte[] domainSeparator;
    private final byte[] permit2Domain;

    @Autowired
    public IntentSigner(WalletProperties props, Credentials credentials) {
        this(props.chainId(), credentials);
    }

    public IntentSigner(long chainId, Credentials credentials) {
        this.key = credentials.getEcKeyPair();
        this.domainSeparator = Hash.sha3(concat(
                keccak(DOMAIN_TYPE), keccak("AgentWallet"), keccak("1"), word(BigInteger.valueOf(chainId))));
        this.permit2Domain = Hash.sha3(concat(keccak("EIP712Domain(string name,uint256 chainId,address verifyingContract)"),
                keccak("Permit2"), word(BigInteger.valueOf(chainId)), word(Numeric.toBigInt(PERMIT2))));
    }

    /** keccak256(0x1901 ‖ Permit2 domain ‖ hashStruct(PermitWitnessTransferFrom)), with spender the settlement contract. */
    public byte[] orderDigest(Order o, String spender) {
        byte[] witness = Hash.sha3(concat(keccak(ORDER_TYPE), word(BigInteger.valueOf(o.orderType().ordinal())),
                word(Numeric.toBigInt(o.tokenOut())), word(o.minAmountOut()), word(Numeric.toBigInt(o.oracle())),
                word(o.triggerPrice()), word(BigInteger.valueOf(o.direction().ordinal()))));
        byte[] permitted = Hash.sha3(concat(keccak(TOKEN_PERMISSIONS_TYPE), word(Numeric.toBigInt(o.tokenIn())), word(o.amountIn())));
        byte[] structHash = Hash.sha3(concat(keccak(PERMIT_WITNESS_TYPE), permitted, word(Numeric.toBigInt(spender)),
                word(o.nonce()), word(BigInteger.valueOf(o.deadline())), witness));
        return Hash.sha3(concat(new byte[] {0x19, 0x01}, permit2Domain, structHash));
    }

    public String recoverOrder(Order order,String spender,String signature) throws SignatureException {
        return recoverHash(orderDigest(order,spender),signature);
    }
    String recoverHash(byte[] digest,String signature) throws SignatureException {
        byte[] sig=Numeric.hexStringToByteArray(signature);
        if(sig.length!=65) throw new SignatureException("Expected a 65-byte EOA signature.");
        byte v=sig[64]<27?(byte)(sig[64]+27):sig[64];
        var data=new Sign.SignatureData(v,Arrays.copyOfRange(sig,0,32),Arrays.copyOfRange(sig,32,64));
        return Keys.toChecksumAddress(Keys.getAddress(Sign.signedMessageHashToKey(digest,data)));
    }
    public String signOrder(Order o, String spender) {
        Sign.SignatureData s = Sign.signMessage(orderDigest(o, spender), key, false);
        return Numeric.toHexString(concat(s.getR(), s.getS(), s.getV()));
    }

    /** keccak256(0x1901 ‖ domainSeparator ‖ hashStruct(intent)). */
    public byte[] digest(SwapIntent i) {
        byte[] structHash = Hash.sha3(concat(
                INTENT_TYPEHASH,
                word(Numeric.toBigInt(i.tokenIn())),
                word(Numeric.toBigInt(i.tokenOut())),
                word(i.amountIn()),
                word(i.minAmountOut()),
                word(i.nonce()),
                word(BigInteger.valueOf(i.deadline())),
                word(i.allowPartialFill() ? BigInteger.ONE : BigInteger.ZERO)));
        return Hash.sha3(concat(new byte[] {0x19, 0x01}, domainSeparator, structHash));
    }

    /** 65-byte r ‖ s ‖ v signature, hex encoded. */
    public String sign(SwapIntent intent) {
        Sign.SignatureData s = Sign.signMessage(digest(intent), key, false);
        return Numeric.toHexString(concat(s.getR(), s.getS(), s.getV()));
    }

    /** Checksummed address that signed exactly this intent. */
    public String recover(SwapIntent intent, String signature) throws SignatureException {
        byte[] sig = Numeric.hexStringToByteArray(signature);
        if (sig.length != 65) throw new SignatureException("expected 65 bytes, got " + sig.length);
        byte v = sig[64] < 27 ? (byte) (sig[64] + 27) : sig[64];
        var data = new Sign.SignatureData(v, Arrays.copyOfRange(sig, 0, 32), Arrays.copyOfRange(sig, 32, 64));
        BigInteger publicKey = Sign.signedMessageHashToKey(digest(intent), data);
        return Keys.toChecksumAddress(Keys.getAddress(publicKey));
    }

    private static byte[] keccak(String s) {
        return Hash.sha3(s.getBytes(UTF_8));
    }

    private static byte[] word(BigInteger value) {
        return Numeric.toBytesPadded(value, 32);
    }

    private static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }
}
