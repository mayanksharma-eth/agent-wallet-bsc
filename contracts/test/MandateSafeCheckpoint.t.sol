// SPDX-License-Identifier: MIT
pragma solidity 0.8.26;
import "forge-std/Test.sol";
import "../src/MandateSafeCheckpoint.sol";

contract CheckpointToken {
    mapping(address=>uint256) public balanceOf;
    mapping(address=>mapping(address=>uint256)) public allowance;
    function mint(address wallet,uint256 amount) external {balanceOf[wallet]+=amount;}
    function spend(address wallet,uint256 amount) external {balanceOf[wallet]-=amount;}
    function approve(address spender,uint256 amount) external returns(bool){allowance[msg.sender][spender]=amount;return true;}
}
contract CheckpointWallet {
    uint256 operation;
    receive() external payable {}
    function begin(MandateSafeCheckpoint checkpoint,address input,address output,uint256 amount,uint256 minimum,uint256 deadline,address[] memory routers) external {
        checkpoint.begin(bytes32(++operation),input,output,amount,minimum,deadline,routers);
    }
    function trade(CheckpointToken input,CheckpointToken output,uint256 spent,uint256 received) external {input.spend(address(this),spent);output.mint(address(this),received);}
    function wrap(CheckpointToken output,uint256 amount) external {payable(address(0xBEEF)).transfer(amount);output.mint(address(this),amount);}
    function approve(CheckpointToken token,address spender,uint256 amount) external {token.approve(spender,amount);}
    function finish(MandateSafeCheckpoint checkpoint,address[] memory routers) external {checkpoint.finish(routers);}
    function invalidate(MandateSafeCheckpoint checkpoint,bytes32 operationId) external {checkpoint.invalidate(operationId);}
}
contract MandateSafeCheckpointTest is Test {
    MandateSafeCheckpoint checkpoint;CheckpointToken input;CheckpointToken output;CheckpointWallet wallet;address[] routers;
    function setUp() public {
        vm.chainId(31337);checkpoint=new MandateSafeCheckpoint();input=new CheckpointToken();output=new CheckpointToken();wallet=new CheckpointWallet();input.mint(address(wallet),100);routers.push(address(0x123));
    }
    function start(uint256 deadline) internal {wallet.begin(checkpoint,address(input),address(output),10,20,deadline,routers);}
    function testExactFullInputMinimumOutputAndClearedAllowancePass() public {
        start(block.timestamp+60);wallet.trade(input,output,10,20);wallet.finish(checkpoint,routers);
        assertEq(input.balanceOf(address(wallet)),90);assertEq(output.balanceOf(address(wallet)),20);
        vm.expectRevert("ALREADY_COMPLETED");wallet.invalidate(checkpoint,bytes32(uint256(1)));
        start(block.timestamp+60); // completed bookkeeping cannot block a later owner-authorized batch
    }
    function testNativeWrapUsesTheWalletBalanceAndHasAnOnchainDeadline() public {
        vm.deal(address(wallet),1 ether);address[] memory none=new address[](0);
        wallet.begin(checkpoint,address(0),address(output),1 ether,1 ether,block.timestamp+60,none);wallet.wrap(output,1 ether);wallet.finish(checkpoint,none);
        assertEq(address(wallet).balance,0);assertEq(output.balanceOf(address(wallet)),1 ether);
    }
    function testTooMuchOrTooLittleInputAndInsufficientOutputAreRejected() public {
        start(block.timestamp+60);wallet.trade(input,output,9,20);vm.expectRevert("INPUT_MISMATCH");wallet.finish(checkpoint,routers);
        wallet.trade(input,output,1,0);wallet.finish(checkpoint,routers);
        start(block.timestamp+60);wallet.trade(input,output,10,19);vm.expectRevert("INSUFFICIENT_OUTPUT");wallet.finish(checkpoint,routers);
    }
    function testRemainingAllowanceAndChangedRouterListAreRejected() public {
        start(block.timestamp+60);wallet.trade(input,output,10,20);wallet.approve(input,routers[0],1);
        vm.expectRevert("ALLOWANCE_REMAINS");wallet.finish(checkpoint,routers);
        wallet.approve(input,routers[0],0);address[] memory none=new address[](0);
        vm.expectRevert("ROUTERS_CHANGED");wallet.finish(checkpoint,none);wallet.finish(checkpoint,routers);
    }
    function testExpiredBookkeepingCanBeClearedButCannotReviveExpiredTerms() public {
        uint256 deadline=block.timestamp+60;start(deadline);vm.warp(deadline+1);
        vm.expectRevert("CHECKPOINT_EXPIRED_OR_MISSING");wallet.finish(checkpoint,routers);
        checkpoint.clearExpired(address(wallet));vm.expectRevert("BOUNDED_TERMS_REQUIRED");start(deadline);
        start(block.timestamp+60);
    }
    function testOtherChainsAndAnEoaCallerCannotOpenACheckpoint() public {
        vm.chainId(56);vm.expectRevert("PRIVATE_FORK_ONLY");start(block.timestamp+60);vm.chainId(31337);
        vm.prank(address(0xCAFE));vm.expectRevert("CONTRACT_WALLET_AND_DISTINCT_TOKENS_REQUIRED");checkpoint.begin(bytes32(0),address(input),address(output),10,20,block.timestamp+60,routers);
    }
    function testCancellationIsPermanent() public {
        wallet.invalidate(checkpoint,bytes32(uint256(1)));vm.expectRevert("OPERATION_NOT_AVAILABLE");start(block.timestamp+60);
        assertTrue(checkpoint.invalidated(address(wallet),bytes32(uint256(1))));
    }
}
