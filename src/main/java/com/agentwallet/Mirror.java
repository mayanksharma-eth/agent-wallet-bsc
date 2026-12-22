package com.agentwallet;

import static org.web3j.protocol.core.DefaultBlockParameterName.LATEST;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Hash;
import org.web3j.crypto.WalletUtils;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.response.VoidResponse;
import org.web3j.protocol.http.HttpService;
import org.web3j.utils.Numeric;

/**
 * Loads an address into the demo wallet, on the fork only: the wallet's BNB and each token in wallet.tokens are set
 * to that address's balances with Anvil's cheat methods, so its owner can try the wallet on their own portfolio.
 * Only the address is read. Its key and signature are never asked for, and the address itself is not changed.
 */
@Component
public class Mirror {

    /** 0.01 BNB: the least the wallet keeps, so a copied address with no BNB can still pay for approvals and swaps. */
    static final BigInteger GAS_FLOOR = BigInteger.TEN.pow(16);

    private final Chain chain;
    private final WalletProperties props;
    private final HttpService rpc;

    public Mirror(Chain chain, WalletProperties props) {
        this.chain = chain;
        this.props = props;
        this.rpc = new HttpService(props.rpcUrl());
    }

    /** The wallet's new balances, by symbol. A token whose balance could not be set is reported, not skipped silently. */
    public synchronized Map<String, String> load(String address) {
        if (!WalletUtils.isValidAddress(address)) throw new IllegalArgumentException("not an address: " + address);
        if (address.equalsIgnoreCase(chain.wallet())) throw new IllegalArgumentException("that is the demo wallet itself");
        var loaded = new LinkedHashMap<String, String>();
        BigInteger bnb;
        try {
            bnb = chain.web3j().ethGetBalance(address, LATEST).send().getBalance().max(GAS_FLOOR);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        anvil("anvil_setBalance", chain.wallet(), Numeric.toHexStringWithPrefix(bnb));
        loaded.put("BNB", new WalletProperties.Token(null, 18).format(bnb));
        props.tokens().forEach((symbol, token) -> {
            BigInteger amount = balanceOf(token.address(), address);
            loaded.put(symbol, setBalanceOf(token.address(), chain.wallet(), amount)
                    ? token.format(amount)
                    : "not loaded: its balances are not in a Solidity mapping at slots 0-19");
        });
        return loaded;
    }

    /**
     * Writes amount at keccak(holder, slot), the Solidity layout of a balance mapping, for slots 0 to 19, and keeps the
     * first write that balanceOf reads back. Each wrong slot is restored at once.
     * ponytail: finds the usual layouts (all five listed tokens); a Vyper or ERC-7201 token isn't found.
     * anvil_dealERC20 finds those, but the pinned local Anvil (1.0 nightly) doesn't have it.
     */
    private boolean setBalanceOf(String token, String holder, BigInteger amount) {
        if (balanceOf(token, holder).equals(amount)) return true;
        String value = Numeric.toHexStringWithPrefixZeroPadded(amount, 64);
        for (int slot = 0; slot < 20; slot++) {
            String key = Numeric.toHexString(Hash.sha3(Numeric.hexStringToByteArray(
                    Numeric.toHexStringNoPrefixZeroPadded(Numeric.toBigInt(holder), 64)
                            + Numeric.toHexStringNoPrefixZeroPadded(BigInteger.valueOf(slot), 64))));
            String old;
            try {
                old = Numeric.toHexStringWithPrefixZeroPadded(Numeric.toBigInt(
                        chain.web3j().ethGetStorageAt(token, Numeric.toBigInt(key), LATEST).send().getData()), 64);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            anvil("anvil_setStorageAt", token, key, value);
            if (balanceOf(token, holder).equals(amount)) return true;
            anvil("anvil_setStorageAt", token, key, old);
        }
        return false;
    }

    private BigInteger balanceOf(String token, String holder) {
        var fn = new Function("balanceOf", List.of(new Address(holder)), List.of(new TypeReference<Uint256>() {}));
        return chain.call(token, fn).map(r -> (BigInteger) r.get(0).getValue())
                .orElseThrow(() -> new IllegalStateException("balanceOf failed on " + token));
    }

    /** A cheat method; on anything but an Anvil fork it fails, so this class can't change a real chain. */
    private void anvil(String method, Object... params) {
        try {
            var r = new Request<>(method, List.of(params), rpc, VoidResponse.class).send();
            if (r.hasError()) {
                throw new IllegalStateException(method + " failed (" + r.getError().getMessage() + "): loading an address needs the Anvil fork");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
