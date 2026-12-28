// SPDX-License-Identifier: MIT
pragma solidity 0.8.26;

interface IBalance {
    function balanceOf(address) external view returns (uint256);
}

/// @notice Never deployed. To simulate a swap before it is signed, the wallet service places this code at the trader's
/// address for the length of one eth_call (a state override), so the approvals and every leg run in order with the
/// trader as msg.sender and nothing is written to the chain.
contract DryRun {
    /// @return received how much more tokenOut the trader holds afterwards. Reverts with the first failing call's reason.
    function run(address[] calldata to, bytes[] calldata data, uint256 value, address tokenOut)
        external
        returns (uint256 received)
    {
        uint256 held = IBalance(tokenOut).balanceOf(address(this));
        for (uint256 i; i < to.length; ++i) {
            (bool ok, bytes memory why) = to[i].call{value: value}(data[i]);
            if (!ok) {
                assembly {
                    revert(add(why, 32), mload(why))
                }
            }
        }
        return IBalance(tokenOut).balanceOf(address(this)) - held;
    }
}
