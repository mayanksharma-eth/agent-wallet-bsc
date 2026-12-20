// SPDX-License-Identifier: MIT
pragma solidity 0.8.26;

import {Test} from "forge-std/Test.sol";
import {MandateOrders, IPermit2, IERC20} from "../src/MandateOrders.sol";

interface IPermit2Full {
    error InvalidSigner();
    error InvalidNonce();
    error SignatureExpired(uint256 signatureDeadline);

    function DOMAIN_SEPARATOR() external view returns (bytes32);
    function invalidateUnorderedNonces(uint256 wordPos, uint256 mask) external;
    function nonceBitmap(address, uint256) external view returns (uint256);
}

interface IPool {
    function slot0() external view returns (uint160 sqrtPriceX96, int24 tick);
}

interface ISwapRouterV3 {
    struct ExactInputSingleParams {
        address tokenIn;
        address tokenOut;
        uint24 fee;
        address recipient;
        uint256 deadline;
        uint256 amountIn;
        uint256 amountOutMinimum;
        uint160 sqrtPriceLimitX96;
    }

    function exactInputSingle(ExactInputSingleParams calldata) external payable returns (uint256);
}

/// A "pool" that reports whatever price it is told to: what a solver would bring if it could pick the oracle.
contract FakePool {
    address public token0;
    address public token1;

    constructor(address t0, address t1) {
        token0 = t0;
        token1 = t1;
    }

    function observe(uint32[] calldata) external pure returns (int56[] memory c, uint160[] memory l) {
        c = new int56[](2);
        l = new uint160[](2);
        c[1] = -887000 * 1800; // a crashed average tick
    }
}

/// Runs against a BSC fork: forge test --fork-url $BSC_RPC_URL (see contracts/README.md).
contract MandateOrdersTest is Test {
    address constant PERMIT2 = 0x000000000022D473030F116dDEE9F6B43aC78BA3;
    address constant WBNB = 0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c;
    address constant USDT = 0x55d398326f99059fF775485246999027B3197955; // token0 of the WBNB/USDT pools
    address constant PCS_V3_ROUTER = 0x1b81D678ffb9C0263b24A97847620C99d213eB14;
    address constant PCS_V2_ROUTER = 0x10ED43C718714eb63d5aA57B78B54704E256024E;
    address constant UNI_V3_ROUTER02 = 0xB971eF87ede563556b2ED4b1C0b0019111Dd85d2;
    address constant UNI_V2_ROUTER = 0x4752ba5DBc23f44D87826276BF6Fd6b1C372aD24;
    address constant ORACLE = 0x172fcD41E0913e95784454622d1c3724f546f849; // PancakeSwap V3 WBNB/USDT 0.01%, the deepest
    address constant THIN_POOL = 0x6805E0E5333c5c3acCF2930Be4734E2b98f4Ce06; // PancakeSwap V3 WBNB/USDT 1%: a few hundred dollars

    // Written out independently of the contract's constants: a mismatch fails every fill.
    bytes32 constant ORDER_TYPEHASH = keccak256(
        "Order(uint8 orderType,address tokenOut,uint256 minAmountOut,address oracle,uint256 triggerPrice,uint8 direction)"
    );
    bytes32 constant PERMIT_TYPEHASH = keccak256(
        "PermitWitnessTransferFrom(TokenPermissions permitted,address spender,uint256 nonce,uint256 deadline,Order witness)"
        "Order(uint8 orderType,address tokenOut,uint256 minAmountOut,address oracle,uint256 triggerPrice,uint8 direction)"
        "TokenPermissions(address token,uint256 amount)"
    );
    bytes32 constant TOKEN_PERMISSIONS_TYPEHASH = keccak256("TokenPermissions(address token,uint256 amount)");

    // Not a well-known test key: those (0xA11CE, Anvil's) carry EIP-7702 delegations on BSC, and Permit2 then asks the
    // delegate for an ERC-1271 signature instead of using ecrecover.
    uint256 constant USER_KEY = uint256(keccak256("mandate fork test user"));
    address user;
    address solver = address(0x501);
    address attacker = address(0xBAD);
    MandateOrders orders;
    uint256 nextNonce = 1000;

    function setUp() public {
        assertEq(block.chainid, 31337, "run with chain id 31337, as Anvil does (foundry.toml)");
        address[] memory routers = new address[](4);
        MandateOrders.Kind[] memory kinds = new MandateOrders.Kind[](4);
        (routers[0], kinds[0]) = (PCS_V3_ROUTER, MandateOrders.Kind.V3);
        (routers[1], kinds[1]) = (PCS_V2_ROUTER, MandateOrders.Kind.V2);
        (routers[2], kinds[2]) = (UNI_V3_ROUTER02, MandateOrders.Kind.V3_ROUTER02);
        (routers[3], kinds[3]) = (UNI_V2_ROUTER, MandateOrders.Kind.V2);
        address[] memory pools = new address[](1);
        pools[0] = ORACLE;
        orders = new MandateOrders(IPermit2(PERMIT2), 600, routers, kinds, pools);

        user = vm.addr(USER_KEY);
        assertEq(user.code.length, 0, "the user must be a plain EOA");
        deal(WBNB, user, 10 ether);
        deal(USDT, user, 10_000 ether);
    }

    // ---------- both trigger directions for both order types, each with tokenIn as token1 (inverted) and token0 ----------

    function test_limit_above_sellWbnb_inverted() public { _roundTrip(MandateOrders.OrderType.LIMIT, MandateOrders.Direction.ABOVE, true); }
    function test_limit_above_buyWbnb() public { _roundTrip(MandateOrders.OrderType.LIMIT, MandateOrders.Direction.ABOVE, false); }
    function test_limit_below_sellWbnb_inverted() public { _roundTrip(MandateOrders.OrderType.LIMIT, MandateOrders.Direction.BELOW, true); }
    function test_limit_below_buyWbnb() public { _roundTrip(MandateOrders.OrderType.LIMIT, MandateOrders.Direction.BELOW, false); }
    function test_stopLoss_below_sellWbnb_inverted() public { _roundTrip(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true); }
    function test_stopLoss_below_buyWbnb() public { _roundTrip(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, false); }
    function test_stopLoss_above_sellWbnb_inverted() public { _roundTrip(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.ABOVE, true); }
    function test_stopLoss_above_buyWbnb() public { _roundTrip(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.ABOVE, false); }

    /// Trigger 2% beyond the TWAP; it must not fill. The price moves 4% past it and holds for the order's TWAP
    /// window; it fills through all three router kinds, the user gets at least minAmountOut, and nobody else gets anything.
    function _roundTrip(MandateOrders.OrderType t, MandateOrders.Direction d, bool sellWbnb) internal {
        MandateOrders.Order memory o = _order(t, d, sellWbnb, 200, 300);
        bytes memory sig = _sign(o);

        vm.expectPartialRevert(MandateOrders.NotTriggered.selector);
        _fill(o, sig, _legs(o.amountIn));

        // The signed price is WBNB's price when selling WBNB, and its inverse when buying it.
        bool wbnbUp = (d == MandateOrders.Direction.ABOVE) == sellWbnb;
        _moveWbnb(o, wbnbUp ? int256(4) : -4);
        _wait(t);

        uint256 userOut = IERC20(o.tokenOut).balanceOf(user);
        uint256 userIn = IERC20(o.tokenIn).balanceOf(user);
        _fill(o, sig, _legs(o.amountIn));

        assertGe(IERC20(o.tokenOut).balanceOf(user) - userOut, o.minAmountOut, "user got at least minAmountOut");
        assertEq(userIn - IERC20(o.tokenIn).balanceOf(user), o.amountIn, "exactly amountIn left the user");
        assertEq(IERC20(o.tokenOut).balanceOf(solver), 0, "solver got none of the output");
        assertEq(IERC20(o.tokenIn).balanceOf(address(orders)) + IERC20(o.tokenOut).balanceOf(address(orders)), 0, "nothing left in the contract");
        assertEq(_allowance(o.tokenIn), 0, "the exact Permit2 allowance is used up");
    }

    // ---------- the trigger ----------

    function test_priceNotReached_doesNotFill() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        bytes memory sig = _sign(o);
        _moveWbnb(o, -2); // a real drop, but not to the trigger
        _wait(o.orderType);
        vm.expectPartialRevert(MandateOrders.NotTriggered.selector);
        _fill(o, sig, _legs(o.amountIn));
    }

    /// A one-block wick, or a flash loan inside the fill's own transaction, barely moves a 10-minute average.
    function test_oneBlockSpike_doesNotTriggerStopLoss() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        bytes memory sig = _sign(o);
        _moveWbnb(o, -20);

        vm.expectPartialRevert(MandateOrders.NotTriggered.selector); // same block as the spike: what a flash loan gets
        _fill(o, sig, _legs(o.amountIn));

        vm.warp(block.timestamp + 1);
        vm.roll(block.number + 1);
        vm.expectPartialRevert(MandateOrders.NotTriggered.selector); // the next block
        _fill(o, sig, _legs(o.amountIn));
    }

    /// The price comes only from an allowlisted pool. A solver cannot bring its own, and cannot swap the signed one.
    function test_solverCannotSupplyAPrice() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);

        MandateOrders.Order memory fake = _copy(o);
        fake.oracle = address(new FakePool(USDT, WBNB));
        bytes memory fakeSig = _sign(fake); // even signed by the user
        vm.expectRevert(abi.encodeWithSelector(MandateOrders.OracleNotAllowed.selector, fake.oracle));
        _fill(fake, fakeSig, _legs(o.amountIn));

        MandateOrders.Order memory thin = _copy(o);
        thin.oracle = THIN_POOL; // a real pool of the pair, cheap to push around
        bytes memory thinSig = _sign(thin);
        vm.expectRevert(abi.encodeWithSelector(MandateOrders.OracleNotAllowed.selector, THIN_POOL));
        _fill(thin, thinSig, _legs(o.amountIn));

        bytes memory sig = _sign(o);
        _moveWbnb(o, -6);
        _wait(o.orderType);
        MandateOrders.Order memory tampered = _copy(o);
        tampered.triggerPrice = o.triggerPrice * 2; // changed after signing
        vm.expectRevert(IPermit2Full.InvalidSigner.selector);
        _fill(tampered, sig, _legs(o.amountIn));
        tampered = _copy(o);
        tampered.minAmountOut = 1;
        vm.expectRevert(IPermit2Full.InvalidSigner.selector);
        _fill(tampered, sig, _legs(o.amountIn));

        _fill(o, sig, _legs(o.amountIn)); // the order as signed still fills
    }

    /// The user's change: a fast crash straight through the trigger. The 10-minute stop-loss TWAP catches up while a
    /// 30-minute one would not, and the stop-loss slippage the user chose lets it fill at or above its floor.
    function test_fastCrash_stopLossFillsAtOrAboveItsFloor() public {
        MandateOrders.Order memory stop = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        MandateOrders.Order memory tight = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 100);
        MandateOrders.Order memory limit = _order(MandateOrders.OrderType.LIMIT, MandateOrders.Direction.BELOW, true, 300, 500);
        bytes memory stopSig = _sign(stop);
        bytes memory tightSig = _sign(tight);
        bytes memory limitSig = _sign(limit);

        _moveWbnb(stop, -6); // one swap, 6% down: 3% past the trigger
        vm.warp(block.timestamp + orders.stopLossTwap());
        vm.roll(block.number + 1);

        vm.expectPartialRevert(MandateOrders.NotTriggered.selector); // the 30-minute average has not got there yet
        _fill(limit, limitSig, _oneLeg(limit.amountIn));

        vm.expectPartialRevert(MandateOrders.InsufficientOutput.selector); // a 1% floor sits above the crashed price
        _fill(tight, tightSig, _oneLeg(tight.amountIn));

        uint256 before = IERC20(USDT).balanceOf(user);
        _fill(stop, stopSig, _oneLeg(stop.amountIn)); // through the crashed pool itself, the worst case
        uint256 got = IERC20(USDT).balanceOf(user) - before;
        assertGe(got, stop.minAmountOut, "filled at or above the floor");
        assertLt(got, stop.amountIn * stop.triggerPrice / 1e18, "and below the trigger price: the crash went through it");
    }

    // ---------- signature, nonce and expiry ----------

    function test_expiredOrder_reverts() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        o.deadline = block.timestamp + 5 minutes;
        bytes memory sig = _sign(o);
        _moveWbnb(o, -6);
        _wait(o.orderType); // triggered, but 10 minutes later
        vm.expectRevert(abi.encodeWithSelector(IPermit2Full.SignatureExpired.selector, o.deadline));
        _fill(o, sig, _legs(o.amountIn));
    }

    function test_replayedSignature_reverts() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        bytes memory sig = _sign(o);
        _moveWbnb(o, -6);
        _wait(o.orderType);
        _fill(o, sig, _legs(o.amountIn));

        vm.prank(user);
        IERC20(WBNB).approve(PERMIT2, o.amountIn); // even with funds and allowance for a second run
        vm.expectRevert(IPermit2Full.InvalidNonce.selector);
        _fill(o, sig, _legs(o.amountIn));
    }

    function test_cancelledOrder_cannotFill() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        bytes memory sig = _sign(o);
        vm.prank(user);
        IPermit2Full(PERMIT2).invalidateUnorderedNonces(o.nonce >> 8, 1 << (o.nonce & 0xff));
        _moveWbnb(o, -6);
        _wait(o.orderType);
        vm.expectRevert(IPermit2Full.InvalidNonce.selector);
        _fill(o, sig, _legs(o.amountIn));
    }

    /// Signed on the fork (chain 31337): the same signature is worthless on BSC mainnet (56), where Permit2 has the same address.
    function test_forkSignature_doesNotWorkOnMainnetChainId() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        bytes memory sig = _sign(o);
        _moveWbnb(o, -6);
        _wait(o.orderType);
        vm.chainId(56);
        vm.expectRevert(IPermit2Full.InvalidSigner.selector);
        _fill(o, sig, _legs(o.amountIn));
    }

    // ---------- execution ----------

    /// The trigger is met; an attacker pushes the execution pool down right before the fill. The user's floor holds.
    function test_sandwich_revertsOnMinAmountOut() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 200, 300);
        bytes memory sig = _sign(o);
        _moveWbnb(o, -4);
        _wait(o.orderType);

        _moveWbnb(o, -14); // front-run in the same block
        vm.expectPartialRevert(MandateOrders.InsufficientOutput.selector);
        _fill(o, sig, _oneLeg(o.amountIn));
    }

    function test_solverCannotRouteElsewhere() public {
        MandateOrders.Order memory o = _order(MandateOrders.OrderType.STOP_LOSS, MandateOrders.Direction.BELOW, true, 300, 500);
        bytes memory sig = _sign(o);
        _moveWbnb(o, -6);
        _wait(o.orderType);

        MandateOrders.Leg[] memory legs = _oneLeg(o.amountIn);
        legs[0].router = WBNB; // e.g. call transfer() on the token itself
        vm.expectRevert(abi.encodeWithSelector(MandateOrders.RouterNotAllowed.selector, WBNB));
        _fill(o, sig, legs);

        legs = _oneLeg(o.amountIn - 1); // keep a wei back
        vm.expectRevert(abi.encodeWithSelector(MandateOrders.LegsDoNotAddUp.selector, o.amountIn - 1, o.amountIn));
        _fill(o, sig, legs);
    }

    // ---------- helpers ----------

    /// Trigger triggerBps beyond the current TWAP in the signed direction; minAmountOut slipBps under the trigger price.
    /// Approves Permit2 for exactly amountIn.
    function _order(MandateOrders.OrderType t, MandateOrders.Direction d, bool sellWbnb, uint256 triggerBps, uint256 slipBps)
        internal
        returns (MandateOrders.Order memory o)
    {
        o.signer = user;
        (o.tokenIn, o.tokenOut, o.amountIn) = sellWbnb ? (WBNB, USDT, 1 ether) : (USDT, WBNB, 500 ether);
        o.nonce = nextNonce++;
        o.deadline = block.timestamp + 1 days;
        o.orderType = t;
        o.oracle = ORACLE;
        o.direction = d;
        uint256 twap = orders.twapPrice(o);
        // Checked against the pool's spot price worked out here from slot0 (price = WBNB per USDT = sqrtP^2 / 2^192),
        // so a wrong orientation in the contract cannot pass by deriving every number from itself.
        (uint160 sqrtP,) = IPool(ORACLE).slot0();
        uint256 sq = uint256(sqrtP) * sqrtP;
        uint256 spot = sellWbnb ? (uint256(1) << 192) * 1e18 / sq : sq * 1e18 >> 192;
        assertApproxEqRel(twap, spot, 0.03e18, "TWAP is tokenOut per tokenIn, near the spot price");
        o.triggerPrice = d == MandateOrders.Direction.ABOVE ? twap * (10_000 + triggerBps) / 10_000 : twap * (10_000 - triggerBps) / 10_000;
        o.minAmountOut = o.amountIn * o.triggerPrice / 1e18 * (10_000 - slipBps) / 10_000;
        uint256 allowance = _allowance(o.tokenIn) + o.amountIn; // exact: the sum of the user's open orders
        vm.prank(user);
        IERC20(o.tokenIn).approve(PERMIT2, allowance);
    }

    /// Permit2 PermitWitnessTransferFrom with the Order witness, domain {name: "Permit2", chainId, verifyingContract}.
    function _sign(MandateOrders.Order memory o) internal view returns (bytes memory) {
        bytes32 domain = keccak256(
            abi.encode(
                keccak256("EIP712Domain(string name,uint256 chainId,address verifyingContract)"), keccak256("Permit2"), block.chainid, PERMIT2
            )
        );
        assertEq(domain, IPermit2Full(PERMIT2).DOMAIN_SEPARATOR());
        bytes32 witness =
            keccak256(abi.encode(ORDER_TYPEHASH, o.orderType, o.tokenOut, o.minAmountOut, o.oracle, o.triggerPrice, o.direction));
        bytes32 structHash = keccak256(
            abi.encode(
                PERMIT_TYPEHASH,
                keccak256(abi.encode(TOKEN_PERMISSIONS_TYPEHASH, o.tokenIn, o.amountIn)),
                address(orders),
                o.nonce,
                o.deadline,
                witness
            )
        );
        (uint8 v, bytes32 r, bytes32 s) = vm.sign(USER_KEY, keccak256(abi.encodePacked("\x19\x01", domain, structHash)));
        return abi.encodePacked(r, s, v);
    }

    /// `memory a = b` aliases a struct; this copies it.
    function _copy(MandateOrders.Order memory o) internal pure returns (MandateOrders.Order memory) {
        return abi.decode(abi.encode(o), (MandateOrders.Order));
    }

    function _fill(MandateOrders.Order memory o, bytes memory sig, MandateOrders.Leg[] memory legs) internal {
        vm.prank(solver);
        orders.fill(o, sig, legs);
    }

    /// Half through the moved oracle pool (PancakeSwap V3), a quarter each through Uniswap V3 and PancakeSwap V2:
    /// every router kind the contract encodes for.
    function _legs(uint256 amount) internal pure returns (MandateOrders.Leg[] memory legs) {
        legs = new MandateOrders.Leg[](3);
        legs[0] = MandateOrders.Leg(PCS_V3_ROUTER, 100, amount - amount / 4 - amount / 4);
        legs[1] = MandateOrders.Leg(UNI_V3_ROUTER02, 500, amount / 4);
        legs[2] = MandateOrders.Leg(PCS_V2_ROUTER, 0, amount / 4);
    }

    function _oneLeg(uint256 amount) internal pure returns (MandateOrders.Leg[] memory legs) {
        legs = new MandateOrders.Leg[](1);
        legs[0] = MandateOrders.Leg(PCS_V3_ROUTER, 100, amount);
    }

    function _wait(MandateOrders.OrderType t) internal {
        vm.warp(block.timestamp + (t == MandateOrders.OrderType.LIMIT ? orders.LIMIT_TWAP() : orders.stopLossTwap()));
        vm.roll(block.number + 1);
    }

    function _allowance(address token) internal view returns (uint256) {
        (bool ok, bytes memory r) = token.staticcall(abi.encodeWithSignature("allowance(address,address)", user, PERMIT2));
        require(ok);
        return abi.decode(r, (uint256));
    }

    /// Swaps on the oracle pool until WBNB's spot price is pct% away from its TWAP for this order.
    function _moveWbnb(MandateOrders.Order memory o, int256 pct) internal {
        uint256 p = orders.twapPrice(o);
        uint256 wbnbInUsdt = o.tokenIn == WBNB ? p : 1e36 / p;
        uint256 target = wbnbInUsdt * uint256(100 + pct) / 100;
        // The pool's price is WBNB per USDT (token1/token0); sqrtPriceX96 = sqrt(price * 2^192).
        uint160 sqrtTarget = uint160(_sqrt((uint256(1e18) << 192) / target));
        (uint160 sqrtNow,) = IPool(ORACLE).slot0();
        // WBNB down means more WBNB per USDT: sell WBNB into the pool. Up: sell USDT.
        (address tokenIn, address tokenOut) = sqrtTarget > sqrtNow ? (WBNB, USDT) : (USDT, WBNB);
        uint256 amount = 10_000_000 ether;
        deal(tokenIn, attacker, amount);
        vm.startPrank(attacker);
        IERC20(tokenIn).approve(PCS_V3_ROUTER, amount);
        ISwapRouterV3(PCS_V3_ROUTER).exactInputSingle(
            ISwapRouterV3.ExactInputSingleParams(tokenIn, tokenOut, 100, attacker, block.timestamp, amount, 0, sqrtTarget)
        );
        vm.stopPrank();
    }

    function _sqrt(uint256 x) internal pure returns (uint256 y) {
        y = x;
        uint256 z = (x + 1) / 2;
        while (z < y) (y, z) = (z, (x / z + z) / 2);
    }
}
