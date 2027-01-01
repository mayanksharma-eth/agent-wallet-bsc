package com.agentwallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.*;
import org.web3j.abi.datatypes.generated.*;
import org.web3j.crypto.Hash;
import org.web3j.crypto.StructuredDataEncoder;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.utils.Numeric;

/** Pinned Safe 1.4.1/1.4.1-L2 identities and exact owner-authorized transaction encoding. */
@Service
class SafeContracts {
    static final String ZERO="0x"+"0".repeat(40);
    record Reference(String safeVersion,String contractsPackage,String deploymentsPackage,String safeProxyRuntimeHash,List<String> safeSingletonRuntimeHashes,String multiSendAddress,String multiSendRuntimeHash,String checkpointRuntimeHash) {}
    record Identity(String address,String singleton,String version,List<String> owners,int threshold,String nonce) {}
    record Call(String to,String value,String data,String purpose) {}
    record SafeTx(String to,String value,String data,int operation,String safeTxGas,String baseGas,String gasPrice,String gasToken,String refundReceiver,String nonce) {}
    private final Chain chain,solver;
    private final WalletProperties props;
    private final ObjectMapper json;
    private final DeveloperCoordination coordination;
    private final Reference reference;
    private final String checkpointCreation,checkpoint;
    SafeContracts(Chain chain,OrderSolver orderSolver,WalletProperties props,ObjectMapper json,DeveloperCoordination coordination) throws Exception {
        this.chain=chain;this.solver=orderSolver.settlementChain();this.props=props;this.json=json;this.coordination=coordination;
        reference=json.readValue(new ClassPathResource("safe-contracts.json").getInputStream(),Reference.class);
        checkpointCreation=new String(new ClassPathResource("MandateSafeCheckpoint.bin").getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.US_ASCII).trim();
        checkpoint=Orders.create2Address(Orders.CREATE2_DEPLOYER,Numeric.cleanHexPrefix(checkpointCreation));
    }
    Reference reference(){return reference;}
    String nonceAt(String address,long block) {
        return ((BigInteger)chain.call(address,new Function("nonce",List.of(),List.of(new TypeReference<Uint256>(){})),new org.web3j.protocol.core.DefaultBlockParameterNumber(BigInteger.valueOf(block)))
                .orElseThrow(()->new DeveloperApiException(503,"SAFE_READ_UNAVAILABLE","Confirmed Safe nonce is unavailable.")).getFirst().getValue()).toString();
    }
    String checkpoint(){return checkpoint;}
    Chain relayer(){return solver;}
    void fork() {
        try {
            if(props.chainId()!=31337||!BigInteger.valueOf(31337).equals(chain.web3j().ethChainId().send().getChainId())||chain.forkBlock()<=0)
                throw new DeveloperApiException(503,"FORK_REQUIRED","Safe transactions require the private BSC fork.");
        }catch(java.io.IOException e){throw new DeveloperApiException(503,"FORK_UNAVAILABLE","The private fork cannot be verified.");}
    }
    private void code(String address,String expected) {
        String deployed=chain.code(address);
        if(deployed==null||deployed.equals("0x")||!Hash.sha3(deployed).equalsIgnoreCase(expected))throw new DeveloperApiException(409,"SAFE_CODE_MISMATCH","A pinned Safe dependency is missing or has unexpected bytecode.");
    }
    Identity identity(String address) {
        fork();address=DeveloperAccess.address(address);code(address,reference.safeProxyRuntimeHash());
        try {
            String storage=chain.web3j().ethGetStorageAt(address,BigInteger.ZERO,DefaultBlockParameterName.LATEST).send().getData();
            if(storage==null||!storage.matches("0x[0-9a-fA-F]{64}"))throw new IllegalArgumentException();
            String singleton="0x"+storage.substring(storage.length()-40);String singletonCode=chain.code(singleton);
            if(singletonCode==null||reference.safeSingletonRuntimeHashes().stream().noneMatch(h->h.equalsIgnoreCase(Hash.sha3(singletonCode))))throw new IllegalArgumentException();
            String version=(String)read(address,"VERSION",List.of(),new TypeReference<Utf8String>(){}).getFirst().getValue();
            @SuppressWarnings("unchecked") var owners=((List<Address>)read(address,"getOwners",List.of(),new TypeReference<DynamicArray<Address>>(){}).getFirst().getValue()).stream().map(Address::getValue).toList();
            int threshold=((BigInteger)read(address,"getThreshold",List.of(),new TypeReference<Uint256>(){}).getFirst().getValue()).intValueExact();
            String nonce=((BigInteger)read(address,"nonce",List.of(),new TypeReference<Uint256>(){}).getFirst().getValue()).toString();
            if(!reference.safeVersion().equals(version)||owners.isEmpty()||owners.size()>64||threshold<1||threshold>16||threshold>owners.size())throw new IllegalArgumentException();
            if(owners.stream().anyMatch(owner->owner.equalsIgnoreCase(chain.wallet())||owner.equalsIgnoreCase(solver.wallet())))throw new DeveloperApiException(409,"EXTERNAL_SAFE_OWNERS_REQUIRED","Shared demo and relayer accounts cannot be Safe owners.");
            return new Identity(address,singleton,version,owners,threshold,nonce);
        }catch(DeveloperApiException e){throw e;}
        catch(Exception invalid){throw new DeveloperApiException(409,"SAFE_IDENTITY_UNSUPPORTED","Use a pinned Safe 1.4.1 proxy with 1–16 required signatures and at most 64 owners.");}
    }
    void infrastructure() {
        fork();code(reference.multiSendAddress(),reference.multiSendRuntimeHash());
        coordination.locked("deployment",checkpoint,()->{
            String existing=chain.code(checkpoint);
            if("0x".equals(existing))try{chain.send(Orders.CREATE2_DEPLOYER,"0x"+"0".repeat(64)+Numeric.cleanHexPrefix(checkpointCreation));}
            catch(Exception unavailable){throw new DeveloperApiException(503,"SAFE_CHECKPOINT_UNAVAILABLE","The fork checkpoint could not be deployed; no Safe transaction was submitted.");}
            code(checkpoint,reference.checkpointRuntimeHash());return null;
        });
    }
    void deployedInfrastructure(){fork();code(reference.multiSendAddress(),reference.multiSendRuntimeHash());code(checkpoint,reference.checkpointRuntimeHash());}
    List<Type> read(String address,String name,List<Type> arguments,TypeReference<?> result) {
        return chain.call(address,new Function(name,arguments,List.of(result))).orElseThrow(()->new DeveloperApiException(503,"SAFE_READ_UNAVAILABLE","A required Safe contract read is unavailable."));
    }
    SafeTx transaction(List<Call> calls,String nonce) {
        var bytes=new StringBuilder("0x");
        for(var call:calls) {
            if(!call.to().matches("0x[0-9a-fA-F]{40}")||!call.data().matches("0x(?:[0-9a-fA-F]{2})*")||new BigInteger(call.value()).signum()<0)throw new IllegalArgumentException("Invalid prepared Safe call.");
            bytes.append("00").append(Numeric.cleanHexPrefix(call.to())).append(Numeric.toHexStringNoPrefixZeroPadded(new BigInteger(call.value()),64))
                    .append(Numeric.toHexStringNoPrefixZeroPadded(BigInteger.valueOf((call.data().length()-2)/2),64)).append(Numeric.cleanHexPrefix(call.data()));
        }
        String data=FunctionEncoder.encode(new Function("multiSend",List.of(new DynamicBytes(Numeric.hexStringToByteArray(bytes.toString()))),List.of()));
        return new SafeTx(reference.multiSendAddress(),"0",data,1,"0","0","0",ZERO,ZERO,nonce);
    }
    SafeTx cancellation(BigInteger operationId,String nonce){
        String data=FunctionEncoder.encode(new Function("invalidate",List.of(new Bytes32(Numeric.toBytesPadded(operationId,32))),List.of()));
        return new SafeTx(checkpoint,"0",data,0,"0","0","0",ZERO,ZERO,nonce);
    }
    boolean invalidatedAt(String safe,BigInteger operationId,long block) {
        return (Boolean)chain.call(checkpoint,new Function("invalidated",List.of(new Address(safe),new Bytes32(Numeric.toBytesPadded(operationId,32))),List.of(new TypeReference<Bool>(){})),new org.web3j.protocol.core.DefaultBlockParameterNumber(BigInteger.valueOf(block)))
                .orElseThrow(()->new DeveloperApiException(503,"SAFE_READ_UNAVAILABLE","Confirmed operation revocation is unavailable.")).getFirst().getValue();
    }
    Map<String,Object> typedData(String safe,SafeTx tx) {
        var fields=List.of(field("to","address"),field("value","uint256"),field("data","bytes"),field("operation","uint8"),field("safeTxGas","uint256"),field("baseGas","uint256"),field("gasPrice","uint256"),field("gasToken","address"),field("refundReceiver","address"),field("nonce","uint256"));
        return Map.of("domain",Map.of("chainId",31337,"verifyingContract",safe),"primaryType","SafeTx","types",Map.of("EIP712Domain",List.of(field("chainId","uint256"),field("verifyingContract","address")),"SafeTx",fields),"message",tx);
    }
    private Map<String,String> field(String name,String type){return Map.of("name",name,"type",type);}
    List<Type> arguments(SafeTx tx) {
        return new ArrayList<>(List.of(new Address(tx.to()),new Uint256(new BigInteger(tx.value())),new DynamicBytes(Numeric.hexStringToByteArray(tx.data())),new Uint8(tx.operation()),
                new Uint256(new BigInteger(tx.safeTxGas())),new Uint256(new BigInteger(tx.baseGas())),new Uint256(new BigInteger(tx.gasPrice())),new Address(tx.gasToken()),new Address(tx.refundReceiver()),new Uint256(new BigInteger(tx.nonce()))));
    }
    String hash(String safe,SafeTx tx) {
        byte[] onchain=(byte[])read(safe,"getTransactionHash",arguments(tx),new TypeReference<Bytes32>(){}).getFirst().getValue();
        try {String local=Numeric.toHexString(new StructuredDataEncoder(json.writeValueAsString(typedData(safe,tx))).hashStructuredData());
            if(!local.equalsIgnoreCase(Numeric.toHexString(onchain)))throw new IllegalArgumentException();return local;
        }catch(Exception mismatch){throw new DeveloperApiException(409,"SAFE_HASH_MISMATCH","Safe transaction hashing does not match the exact typed data.");}
    }
    boolean signatures(String safe,SafeTx tx,String signature) {
        if(signature==null||!signature.matches("0x(?:[0-9a-fA-F]{2}){1,16384}"))return false;
        try {
            byte[] encoded=(byte[])read(safe,"encodeTransactionData",arguments(tx),new TypeReference<DynamicBytes>(){}).getFirst().getValue();
            String data=FunctionEncoder.encode(new Function("checkSignatures",List.of(new Bytes32(Numeric.hexStringToByteArray(hash(safe,tx))),new DynamicBytes(encoded),new DynamicBytes(Numeric.hexStringToByteArray(signature))),List.of()));
            var response=chain.web3j().ethCall(new Transaction(solver.wallet(),null,null,BigInteger.valueOf(2000000),safe,BigInteger.ZERO,data),DefaultBlockParameterName.LATEST).send();
            return !response.hasError()&&!response.isReverted();
        }catch(DeveloperApiException e){throw e;}catch(Exception invalid){return false;}
    }
    String execution(SafeTx tx,String signature) {
        var args=arguments(tx);args.removeLast();args.add(new DynamicBytes(Numeric.hexStringToByteArray(signature)));
        return FunctionEncoder.encode(new Function("execTransaction",args,List.of(new TypeReference<Bool>(){})));
    }
    String begin(SwapIntent intent,List<String> routers) {
        String input=SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn())?ZERO:intent.tokenIn();
        return FunctionEncoder.encode(new Function("begin",List.of(new Bytes32(Numeric.toBytesPadded(intent.nonce(),32)),new Address(input),new Address(intent.tokenOut()),new Uint256(intent.amountIn()),new Uint256(intent.minAmountOut()),new Uint256(BigInteger.valueOf(intent.deadline())),new DynamicArray<>(Address.class,routers.stream().map(Address::new).toList())),List.of()));
    }
    String finish(List<String> routers){return FunctionEncoder.encode(new Function("finish",List.of(new DynamicArray<>(Address.class,routers.stream().map(Address::new).toList())),List.of()));}
}
