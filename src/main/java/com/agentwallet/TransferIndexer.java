package com.agentwallet;

import com.agentwallet.Store.Transfer;
import com.agentwallet.WalletProperties.Token;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.web3j.crypto.Keys;
import org.web3j.protocol.core.DefaultBlockParameterNumber;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.EthLog;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.utils.Numeric;

/** Polls ERC-20 Transfer logs to or from the wallet for allowlisted tokens and stores them. */
@Component
public class TransferIndexer {

    private static final Logger log = LoggerFactory.getLogger(TransferIndexer.class);

    private final Chain chain;
    private final Store store;
    private final WalletProperties props;
    private final List<String> tokens;
    private final String walletTopic;
    // ponytail: in-memory cursor that starts at the head on boot; persist it if transfers made while the service is down must be backfilled
    private long cursor = -1;

    public TransferIndexer(Chain chain, Store store, WalletProperties props) {
        this.chain = chain;
        this.store = store;
        this.props = props;
        this.tokens = props.tokens().values().stream().map(Token::address).toList();
        this.walletTopic = "0x" + "0".repeat(24) + chain.wallet().substring(2).toLowerCase();
    }

    @Scheduled(fixedDelay = 3000)
    public void poll() {
        try {
            long head = chain.web3j().ethBlockNumber().send().getBlockNumber().longValueExact();
            // first poll, or the fork was re-forked at a newer block (the public demo does that every 45 minutes):
            // start from the new head instead of asking for thousands of upstream blocks
            if (cursor < 0 || head < cursor || head - cursor > 1_000) cursor = head;
            if (head == cursor) return;
            index(cursor + 1, head, true);
            index(cursor + 1, head, false);
            cursor = head;
        } catch (Exception e) {
            log.warn("transfer indexer: {}", e.getMessage());
        }
    }

    private void index(long from, long to, boolean outgoing) throws Exception {
        var filter = new EthFilter(new DefaultBlockParameterNumber(from), new DefaultBlockParameterNumber(to), tokens);
        filter.addSingleTopic(WalletService.TRANSFER_TOPIC);
        if (outgoing) {
            filter.addSingleTopic(walletTopic);
        } else {
            filter.addNullTopic();
            filter.addSingleTopic(walletTopic);
        }
        EthLog logs = chain.web3j().ethGetLogs(filter).send();
        if (logs.hasError()) throw new IllegalStateException(logs.getError().getMessage());
        for (EthLog.LogResult<?> result : logs.getLogs()) {
            Log l = (Log) result.get();
            if (l.getTopics().size() != 3) continue;
            String symbol = props.symbol(l.getAddress());
            store.upsert(new Transfer(l.getTransactionHash(), l.getLogIndex().intValueExact(),
                    l.getBlockNumber().longValueExact(), symbol, address(l.getTopics().get(1)),
                    address(l.getTopics().get(2)), props.tokens().get(symbol).format(Numeric.toBigInt(l.getData()))));
        }
    }

    private static String address(String topic) {
        return Keys.toChecksumAddress("0x" + topic.substring(26));
    }
}
