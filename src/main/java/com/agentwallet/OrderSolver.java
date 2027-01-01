package com.agentwallet;

import com.agentwallet.Solver.Plan;
import com.agentwallet.Store.OrderRow;
import com.agentwallet.WalletProperties.Token;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.http.HttpService;

/**
 * A solver, run in-process for the demo but trusted with nothing: its own key, which pays gas and holds no user funds.
 * It watches signed orders and the on-chain trigger, lets the solvers compete for the best route across every pool,
 * and sends MandateOrders.fill through the settlement RPC (a private one, so the fill skips the public mempool).
 * It can choose only routers, fee tiers and amounts; the contract checks everything else and reverts otherwise.
 */
@Component
class OrderSolver {

    private static final Logger log = LoggerFactory.getLogger(OrderSolver.class);

    private final Orders orders;
    private final Store store;
    private final Dexes dexes;
    private final WalletProperties props;
    private final Chain chain;

    OrderSolver(Orders orders, Store store, Dexes dexes, WalletProperties props, Web3j web3j) {
        this.orders = orders;
        this.store = store;
        this.dexes = dexes;
        this.props = props;
        Web3j settlementRpc = Web3j.build(new HttpService(props.orders().settlementRpcUrl()));
        this.chain = new Chain(web3j, Credentials.create(props.orders().solverKey()), props.chainId(), settlementRpc);
    }

    Chain settlementChain() {return chain;}
    @org.springframework.beans.factory.annotation.Autowired
    void coordination(DeveloperCoordination coordination) {chain.coordination(coordination);}

    @Scheduled(fixedDelay = 5000, initialDelay = 8000)
    public void tick() {
        for (OrderRow r : store.openOrders()) {
            try {
                fill(r);
            } catch (Exception e) {
                String why = String.valueOf(e.getMessage());
                store.noteOrder(r.id(), "solver: fill failed, will retry: " + why.substring(0, Math.min(why.length(), 900)));
            }
        }
    }

    private void fill(OrderRow r) throws Exception {
        Order o = r.order();
        if (o.deadline() <= chain.time() || !orders.triggered(o).met()) return;
        Token in = props.token(o.tokenIn()), out = props.token(o.tokenOut());
        Solver solver = new Solver(dexes.routes(), o.amountIn(), (route, a) -> dexes.quote(route, in.address(), out.address(), a));
        Optional<Plan> best = Solver.winner(solver.bids("competition", null));
        String symOut = props.symbol(o.tokenOut());
        if (best.isEmpty()) {
            store.noteOrder(r.id(), "triggered; no pool can take the whole amount right now");
            return;
        }
        if (best.get().amountOut().compareTo(o.minAmountOut()) < 0) {
            store.noteOrder(r.id(), "triggered; the best route (" + best.get().describe() + ") pays " + out.format(best.get().amountOut())
                    + " " + symOut + ", under the signed minimum " + out.format(o.minAmountOut()) + ": waiting");
            return;
        }
        TransactionReceipt receipt = chain.send(orders.settlement(), Orders.fillCalldata(o, r.signature(), best.get().legs()));
        log.info("solver filled order {} via {} in {}", r.id(), best.get().describe(), receipt.getTransactionHash());
    }
}
