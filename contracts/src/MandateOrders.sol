// SPDX-License-Identifier: MIT
pragma solidity 0.8.26;

import {OracleMath} from "./OracleMath.sol";

interface IERC20 {
    function balanceOf(address) external view returns (uint256);
    function approve(address, uint256) external returns (bool);
}

interface IPermit2 {
    struct TokenPermissions {
        address token;
        uint256 amount;
    }

    struct PermitTransferFrom {
        TokenPermissions permitted;
        uint256 nonce;
        uint256 deadline;
    }

    struct SignatureTransferDetails {
        address to;
        uint256 requestedAmount;
    }

    function permitWitnessTransferFrom(
        PermitTransferFrom memory permit,
        SignatureTransferDetails calldata transferDetails,
        address owner,
        bytes32 witness,
        string calldata witnessTypeString,
        bytes calldata signature
    ) external;
}

interface IV3Pool {
    function token0() external view returns (address);
    function token1() external view returns (address);
    function observe(uint32[] calldata secondsAgos) external view returns (int56[] memory, uint160[] memory);
}

/// @title Limit and stop-loss orders for Mandate
/// @notice The user signs one Permit2 PermitWitnessTransferFrom with an Order as its witness. That signature fixes the
/// token and exact amount in, this contract as the only spender, the nonce, the expiry (deadline) and every order term.
/// Anyone may call fill(): a solver chooses only how to route (allowlisted router, fee tier and amount per leg).
/// It never supplies a price or a recipient. Holds no funds between calls.
contract MandateOrders {
    enum OrderType {
        LIMIT,
        STOP_LOSS
    }

    enum Direction {
        ABOVE, // fill when the TWAP price is at or above triggerPrice
        BELOW // fill when the TWAP price is at or below triggerPrice
    }

    enum Kind {
        NONE,
        V2, // UniswapV2Router02-style swapExactTokensForTokens
        V3, // SwapRouter exactInputSingle with a deadline field (PancakeSwap V3)
        V3_ROUTER02 // SwapRouter02 exactInputSingle without a deadline field (Uniswap V3)
    }

    /// signer, tokenIn, amountIn, nonce and deadline are signed in Permit2's envelope; the rest is the witness.
    struct Order {
        address signer;
        address tokenIn;
        uint256 amountIn;
        uint256 nonce;
        uint256 deadline;
        OrderType orderType;
        address tokenOut;
        uint256 minAmountOut;
        address oracle; // a V3 pool of this pair, on the oracle allowlist
        uint256 triggerPrice; // tokenOut per 1e18 of tokenIn, in raw units
        Direction direction;
    }

    struct Leg {
        address router;
        uint24 fee; // V3 fee tier; ignored for V2
        uint256 amountIn;
    }

    struct V3Params {
        address tokenIn;
        address tokenOut;
        uint24 fee;
        address recipient;
        uint256 deadline;
        uint256 amountIn;
        uint256 amountOutMinimum;
        uint160 sqrtPriceLimitX96;
    }

    struct V3Params02 {
        address tokenIn;
        address tokenOut;
        uint24 fee;
        address recipient;
        uint256 amountIn;
        uint256 amountOutMinimum;
        uint160 sqrtPriceLimitX96;
    }

    bytes32 public constant ORDER_TYPEHASH = keccak256(
        "Order(uint8 orderType,address tokenOut,uint256 minAmountOut,address oracle,uint256 triggerPrice,uint8 direction)"
    );
    /// Permit2 appends this to "PermitWitnessTransferFrom(TokenPermissions permitted,address spender,uint256 nonce,uint256 deadline,".
    string public constant WITNESS_TYPE_STRING =
        "Order witness)Order(uint8 orderType,address tokenOut,uint256 minAmountOut,address oracle,uint256 triggerPrice,uint8 direction)TokenPermissions(address token,uint256 amount)";

    uint32 public constant LIMIT_TWAP = 30 minutes;
    /// Shorter, so a stop-loss reacts within minutes of a fast drop. Still long enough that a one-block spike moves the
    /// average by under 1/300 of the spike.
    uint32 public immutable stopLossTwap;
    IPermit2 public immutable permit2;
    mapping(address => Kind) public routerKind;
    mapping(address => bool) public oraclePool;
    uint256 private locked = 1;

    event Filled(address indexed signer, uint256 indexed nonce, address indexed solver, uint256 amountIn, uint256 amountOut);

    error NotTriggered(uint256 twapPrice, uint256 triggerPrice);
    error OracleNotAllowed(address pool);
    error OracleWrongPair(address pool);
    error RouterNotAllowed(address router);
    error LegsDoNotAddUp(uint256 legs, uint256 amountIn);
    error InsufficientOutput(uint256 received, uint256 minAmountOut);
    error FundsLeftBehind();
    error BadOrder();
    error Reentrancy();

    constructor(
        IPermit2 permit2_,
        uint32 stopLossTwap_,
        address[] memory routers,
        Kind[] memory kinds,
        address[] memory oraclePools
    ) {
        require(stopLossTwap_ >= 5 minutes && stopLossTwap_ <= 10 minutes, "stop-loss TWAP must be 5 to 10 minutes");
        require(routers.length == kinds.length, "one kind per router");
        permit2 = permit2_;
        stopLossTwap = stopLossTwap_;
        for (uint256 i; i < routers.length; i++) {
            require(kinds[i] != Kind.NONE, "router kind");
            routerKind[routers[i]] = kinds[i];
        }
        for (uint256 i; i < oraclePools.length; i++) {
            oraclePool[oraclePools[i]] = true;
        }
    }

    /// @notice Fills a signed order whose trigger is met. Reverts unless every check passes; nothing is partly done.
    function fill(Order calldata o, bytes calldata signature, Leg[] calldata legs) external {
        if (locked != 1) revert Reentrancy();
        locked = 2;
        if (o.tokenIn == o.tokenOut || o.minAmountOut == 0) revert BadOrder();

        (bool met, uint256 price) = triggered(o);
        if (!met) revert NotTriggered(price, o.triggerPrice);

        uint256 sum;
        for (uint256 i; i < legs.length; i++) {
            sum += legs[i].amountIn;
        }
        if (legs.length == 0 || sum != o.amountIn) revert LegsDoNotAddUp(sum, o.amountIn);

        uint256 outBefore = IERC20(o.tokenOut).balanceOf(o.signer);
        uint256 inBefore = IERC20(o.tokenIn).balanceOf(address(this));

        // Checks the signature over every field above, burns the nonce, enforces the deadline and pulls exactly amountIn.
        permit2.permitWitnessTransferFrom(
            IPermit2.PermitTransferFrom(IPermit2.TokenPermissions(o.tokenIn, o.amountIn), o.nonce, o.deadline),
            IPermit2.SignatureTransferDetails(address(this), o.amountIn),
            o.signer,
            _witness(o),
            WITNESS_TYPE_STRING,
            signature
        );

        for (uint256 i; i < legs.length; i++) {
            _swap(o, legs[i]);
        }

        if (IERC20(o.tokenIn).balanceOf(address(this)) != inBefore) revert FundsLeftBehind();
        // What the signer actually holds now, not what any router or solver reports.
        uint256 received = IERC20(o.tokenOut).balanceOf(o.signer) - outBefore;
        if (received < o.minAmountOut) revert InsufficientOutput(received, o.minAmountOut);

        emit Filled(o.signer, o.nonce, msg.sender, o.amountIn, received);
        locked = 1;
    }

    /// @notice Whether the trigger is met now, and the TWAP price it was judged on (tokenOut per 1e18 tokenIn).
    function triggered(Order calldata o) public view returns (bool met, uint256 price) {
        price = twapPrice(o);
        met = o.direction == Direction.ABOVE ? price >= o.triggerPrice : price <= o.triggerPrice;
    }

    /// @notice Time-weighted price of tokenIn in tokenOut from the order's oracle pool: 30 minutes for a limit order,
    /// stopLossTwap for a stop-loss. The pool must be on the allowlist and trade exactly this pair.
    function twapPrice(Order calldata o) public view returns (uint256) {
        if (!oraclePool[o.oracle]) revert OracleNotAllowed(o.oracle);
        IV3Pool pool = IV3Pool(o.oracle);
        bool inIsToken0 = o.tokenIn == pool.token0();
        if (!(inIsToken0 ? o.tokenOut == pool.token1() : o.tokenIn == pool.token1() && o.tokenOut == pool.token0())) {
            revert OracleWrongPair(o.oracle);
        }

        uint32 window = o.orderType == OrderType.LIMIT ? LIMIT_TWAP : stopLossTwap;
        uint32[] memory ago = new uint32[](2);
        ago[0] = window;
        (int56[] memory cumulative,) = pool.observe(ago);
        int56 delta = cumulative[1] - cumulative[0];
        int24 tick = int24(delta / int56(uint56(window)));
        if (delta < 0 && delta % int56(uint56(window)) != 0) tick--; // round toward negative infinity

        // The pool's tick prices token1 in token0; tokenOut per tokenIn is its inverse when tokenIn is token1.
        return OracleMath.quoteAtTick(inIsToken0 ? tick : -tick, 1e18);
    }

    function _witness(Order calldata o) private pure returns (bytes32) {
        return keccak256(
            abi.encode(ORDER_TYPEHASH, o.orderType, o.tokenOut, o.minAmountOut, o.oracle, o.triggerPrice, o.direction)
        );
    }

    /// The contract writes the calldata itself, so the output can only go to the signer.
    function _swap(Order calldata o, Leg calldata l) private {
        Kind kind = routerKind[l.router];
        if (kind == Kind.NONE) revert RouterNotAllowed(l.router);
        _approve(o.tokenIn, l.router, l.amountIn);

        bytes memory data;
        if (kind == Kind.V2) {
            address[] memory path = new address[](2);
            path[0] = o.tokenIn;
            path[1] = o.tokenOut;
            data = abi.encodeWithSelector(0x38ed1739, l.amountIn, 0, path, o.signer, block.timestamp);
        } else if (kind == Kind.V3) {
            data = abi.encodeWithSelector(
                0x414bf389, V3Params(o.tokenIn, o.tokenOut, l.fee, o.signer, block.timestamp, l.amountIn, 0, 0)
            );
        } else {
            data = abi.encodeWithSelector(0x04e45aaf, V3Params02(o.tokenIn, o.tokenOut, l.fee, o.signer, l.amountIn, 0, 0));
        }
        // Each leg's minimum is 0: the whole fill is held to minAmountOut by the signer's balance check after all legs.
        (bool ok, bytes memory ret) = l.router.call(data);
        if (!ok) {
            assembly {
                revert(add(ret, 32), mload(ret))
            }
        }
    }

    /// approve() that also accepts tokens which return nothing.
    function _approve(address token, address spender, uint256 amount) private {
        (bool ok, bytes memory ret) = token.call(abi.encodeCall(IERC20.approve, (spender, amount)));
        require(ok && (ret.length == 0 || abi.decode(ret, (bool))), "approve failed");
    }
}
