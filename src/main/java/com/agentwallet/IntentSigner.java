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
 * EIP-712 signing and recovery for {@link SwapIntent}.
 * Domain: {name: "AgentWallet", version: "1", chainId}. Any change to any field changes the digest,
 * so the recovered signer no longer matches the wallet.
 */
@Component
public class IntentSigner {

    static final String DOMAIN_TYPE = "EIP712Domain(string name,string version,uint256 chainId)";
    static final String INTENT_TYPE = "SwapIntent(address tokenIn,address tokenOut,uint256 amountIn,"
            + "uint256 minAmountOut,uint256 nonce,uint256 deadline,bool allowPartialFill)";

    private static final byte[] INTENT_TYPEHASH = keccak(INTENT_TYPE);

    private final ECKeyPair key;
    private final byte[] domainSeparator;

    @Autowired
    public IntentSigner(WalletProperties props, Credentials credentials) {
        this(props.chainId(), credentials);
    }

    public IntentSigner(long chainId, Credentials credentials) {
        this.key = credentials.getEcKeyPair();
        this.domainSeparator = Hash.sha3(concat(
                keccak(DOMAIN_TYPE), keccak("AgentWallet"), keccak("1"), word(BigInteger.valueOf(chainId))));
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
