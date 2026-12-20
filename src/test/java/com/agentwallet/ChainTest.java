package com.agentwallet;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.EthCall;

/** Which eth_call failures are asked again: the node's own, never a revert (a thin pool's quote must fail fast). */
class ChainTest {

    @Test
    void onlyNodeFailuresAreRetried() {
        // what Anvil answered when the public RPC timed out on an oracle pool's storage
        assertThat(Chain.nodeError(failed(-32603, "failed to get storage for 0x6fe9E9de56356F7eDBfcBB29FAB7cd69471a4869 at 852: "
                + "error sending request for url (https://bsc-rpc.publicnode.com/); operation timed out", null))).isTrue();
        assertThat(Chain.nodeError(failed(3, "execution reverted: custom error 0x6ceb8e41", "0x6ceb8e41"))).isFalse();
        assertThat(Chain.nodeError(failed(-32000, "execution reverted", null))).isFalse();   // geth's revert without data
        var ok = new EthCall();
        ok.setResult("0x01");
        assertThat(Chain.nodeError(ok)).isFalse();
    }

    private static EthCall failed(int code, String message, String data) {
        var error = new Response.Error(code, message);
        error.setData(data);
        var r = new EthCall();
        r.setError(error);
        return r;
    }
}
