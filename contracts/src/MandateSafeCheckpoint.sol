// SPDX-License-Identifier: MIT
pragma solidity 0.8.26;

interface ICheckpointToken {
    function balanceOf(address wallet) external view returns (uint256);
    function allowance(address wallet,address spender) external view returns (uint256);
}

/// @notice Fork-only balance/allowance postconditions inside one owner-authorized Safe transaction.
/// @dev Holds no funds, grants no module authority, and does not validate or replace Safe owner signatures.
contract MandateSafeCheckpoint {
    struct Checkpoint {
        bytes32 operationId;
        address tokenIn;
        address tokenOut;
        uint256 inputBefore;
        uint256 outputBefore;
        uint256 exactInput;
        uint256 minimumOutput;
        uint256 deadline;
        bytes32 routersHash;
    }
    mapping(address=>Checkpoint) private checkpoints;
    mapping(address=>mapping(bytes32=>bool)) public completed;
    mapping(address=>mapping(bytes32=>bool)) public invalidated;
    event Completed(address indexed wallet,bytes32 indexed operationId,address tokenIn,address tokenOut,uint256 spent,uint256 received);
    event Invalidated(address indexed wallet,bytes32 indexed operationId);

    function begin(bytes32 operationId,address tokenIn,address tokenOut,uint256 exactInput,uint256 minimumOutput,uint256 deadline,address[] calldata routers) external {
        require(block.chainid==31337,"PRIVATE_FORK_ONLY");
        require(msg.sender.code.length>0&&tokenOut.code.length>0&&tokenIn!=tokenOut,"CONTRACT_WALLET_AND_DISTINCT_TOKENS_REQUIRED");
        require(exactInput>0&&minimumOutput>0&&block.timestamp<=deadline,"BOUNDED_TERMS_REQUIRED");
        require(routers.length<=16,"TOO_MANY_ROUTERS");
        require(!completed[msg.sender][operationId]&&!invalidated[msg.sender][operationId],"OPERATION_NOT_AVAILABLE");
        require(checkpoints[msg.sender].deadline==0,"CHECKPOINT_ALREADY_ACTIVE");
        uint256 input=tokenIn==address(0)?msg.sender.balance:ICheckpointToken(tokenIn).balanceOf(msg.sender);
        checkpoints[msg.sender]=Checkpoint(operationId,tokenIn,tokenOut,input,ICheckpointToken(tokenOut).balanceOf(msg.sender),exactInput,minimumOutput,deadline,keccak256(abi.encode(routers)));
    }
    function finish(address[] calldata routers) external {
        require(block.chainid==31337,"PRIVATE_FORK_ONLY");
        Checkpoint memory checkpoint=checkpoints[msg.sender];
        require(checkpoint.deadline!=0&&block.timestamp<=checkpoint.deadline,"CHECKPOINT_EXPIRED_OR_MISSING");
        require(keccak256(abi.encode(routers))==checkpoint.routersHash,"ROUTERS_CHANGED");
        uint256 input=checkpoint.tokenIn==address(0)?msg.sender.balance:ICheckpointToken(checkpoint.tokenIn).balanceOf(msg.sender);
        uint256 output=ICheckpointToken(checkpoint.tokenOut).balanceOf(msg.sender);
        require(input<=checkpoint.inputBefore&&checkpoint.inputBefore-input==checkpoint.exactInput,"INPUT_MISMATCH");
        require(output>=checkpoint.outputBefore&&output-checkpoint.outputBefore>=checkpoint.minimumOutput,"INSUFFICIENT_OUTPUT");
        for(uint256 i=0;i<routers.length;i++)require(ICheckpointToken(checkpoint.tokenIn).allowance(msg.sender,routers[i])==0,"ALLOWANCE_REMAINS");
        delete checkpoints[msg.sender];
        completed[msg.sender][checkpoint.operationId]=true;
        emit Completed(msg.sender,checkpoint.operationId,checkpoint.tokenIn,checkpoint.tokenOut,checkpoint.exactInput,output-checkpoint.outputBefore);
    }
    /// @notice A separately owner-authorized Safe call permanently revokes this exact operation without moving funds.
    function invalidate(bytes32 operationId) external {
        require(block.chainid==31337&&msg.sender.code.length>0,"CONTRACT_WALLET_ON_PRIVATE_FORK_REQUIRED");
        require(!completed[msg.sender][operationId],"ALREADY_COMPLETED");
        invalidated[msg.sender][operationId]=true;
        if(checkpoints[msg.sender].operationId==operationId)delete checkpoints[msg.sender];
        emit Invalidated(msg.sender,operationId);
    }
    /// @notice Only expired bookkeeping can be removed; it cannot revive any expired signed batch.
    function clearExpired(address wallet) external {
        require(block.chainid==31337&&checkpoints[wallet].deadline!=0&&block.timestamp>checkpoints[wallet].deadline,"NOT_EXPIRED");
        delete checkpoints[wallet];
    }
}
