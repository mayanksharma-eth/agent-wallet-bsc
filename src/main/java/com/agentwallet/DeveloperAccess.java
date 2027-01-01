package com.agentwallet;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.protocol.core.methods.response.VoidResponse;
import org.web3j.utils.Numeric;

/** Wallet ownership authenticates an application account; it never signs a trade. */
@Service
public class DeveloperAccess {
    public record Challenge(String id,String wallet,String message,long expiresAt) {}
    public record Login(String token,String wallet,long expiresAt,List<String> scopes) {}
    public record KeyView(String id,String name,List<String> scopes,String kind,long createdAt,long expiresAt,boolean revoked) {}
    public record CreatedKey(String token,KeyView key) {}
    private record Proof(String wallet,String message,long expires,boolean consumed) {}
    private final DeveloperStore store;
    private final JdbcClient db;
    private final Chain chain;
    private final WalletProperties props;
    private final String origin,host;
    private final boolean fundingEnabled;
    private WalletSignatures signatures;
    @org.springframework.beans.factory.annotation.Autowired
    void signatures(WalletSignatures signatures){this.signatures=signatures;}
    public DeveloperAccess(DeveloperStore store,JdbcClient db,Chain chain,WalletProperties props,
            @Value("${mandate.sandbox-url:https://demo.mandate.fund}") String origin,
            @Value("${mandate.sandbox-funding-enabled:false}") boolean fundingEnabled) {
        this.store=store;this.db=db;this.chain=chain;this.props=props;
        var uri=java.net.URI.create(origin);this.origin=uri.getScheme()+"://"+uri.getAuthority();this.host=uri.getAuthority();
        this.fundingEnabled=fundingEnabled;
    }
    public boolean fundingEnabled() { return fundingEnabled && props.chainId()==31337; }
    static String address(String wallet) {
        if(wallet==null || !wallet.matches("0x[0-9a-fA-F]{40}") || Numeric.toBigInt(wallet).signum()==0)
            throw new IllegalArgumentException("A non-zero wallet address is required.");
        return wallet.toLowerCase(java.util.Locale.ROOT);
    }
    void fork() {
        if(props.chainId()!=31337) throw new DeveloperApiException(503,"SANDBOX_ONLY","This service is restricted to chain 31337.");
    }
    public Challenge challenge(String wallet,String purpose,String subject) {
        return store.capacity("challenges-capacity",()->challengeLocked(wallet,purpose,subject));
    }
    private Challenge challengeLocked(String wallet,String purpose,String subject) {
        fork();wallet=address(wallet);
        if(db.sql("SELECT count(*) FROM developer_wallet_challenges WHERE wallet=? AND created_at>? AND consumed=FALSE")
                .params(wallet,DeveloperStore.now()-60).query(Integer.class).single()>=5)
            throw new DeveloperApiException(429,"CHALLENGE_LIMIT","Too many active ownership challenges; wait one minute.");
        String id=DeveloperStore.id();long now=DeveloperStore.now(),expires=now+300;
        String action="login".equals(purpose) ? "Sign in to the Mandate developer sandbox. This does not authorize a transaction or wallet spending."
                : "Request disposable BNB and WBNB on the private Mandate fork. This does not authorize a transaction or wallet spending.";
        String message=host+" wants you to sign in with your Ethereum account:\n"+Keys.toChecksumAddress(wallet)+"\n\n"+action
                +"\n\nURI: "+origin+"\nVersion: 1\nChain ID: 31337\nNonce: "+store.secret().substring(0,32)
                +"\nIssued At: "+Instant.ofEpochSecond(now)+"\nExpiration Time: "+Instant.ofEpochSecond(expires)
                +"\nRequest ID: "+id+"\nResources:\n- urn:mandate:purpose:"+purpose+"\n- urn:mandate:subject:"+DeveloperStore.hash(subject);
        db.sql("INSERT INTO developer_wallet_challenges(id,wallet,purpose,subject,message,expires,created_at) VALUES(?,?,?,?,?,?,?)")
                .params(id,wallet,purpose,subject,message,expires,now).update();
        return new Challenge(id,Keys.toChecksumAddress(wallet),message,expires);
    }
    String consume(String id,String signature,String purpose,String subject) {
        fork();
        Proof proof=db.sql("SELECT wallet,message,expires,consumed FROM developer_wallet_challenges WHERE id=? AND purpose=? AND subject=?")
                .params(id,purpose,subject).query((r,n)->new Proof(r.getString(1),r.getString(2),r.getLong(3),r.getBoolean(4)))
                .optional().orElseThrow(DeveloperApiException::notFound);
        if(proof.expires()<=DeveloperStore.now() || proof.consumed()) throw new DeveloperApiException(410,"CHALLENGE_EXPIRED","Ownership challenge expired or was already used.");
        if(!valid(proof.wallet(),proof.message(),signature)) throw new DeveloperApiException(403,"WALLET_PROOF_REQUIRED","The wallet ownership signature does not match this challenge.");
        if(db.sql("UPDATE developer_wallet_challenges SET consumed=TRUE WHERE id=? AND consumed=FALSE AND expires>?").params(id,DeveloperStore.now()).update()!=1)
            throw new DeveloperApiException(410,"CHALLENGE_EXPIRED","Ownership challenge expired or was already used.");
        return proof.wallet();
    }
    private boolean valid(String wallet,String message,String signature) {
        if(signatures!=null)return signatures.personal(wallet,message,signature);
        if(signature==null || !signature.matches("0x[0-9a-fA-F]{130}")) return false;
        try {
            byte[] bytes=Numeric.hexStringToByteArray(signature);
            byte v=bytes[64]<27 ? (byte)(bytes[64]+27):bytes[64];
            var data=new Sign.SignatureData(v,Arrays.copyOfRange(bytes,0,32),Arrays.copyOfRange(bytes,32,64));
            return Keys.getAddress(Sign.signedPrefixedMessageToKey(message.getBytes(StandardCharsets.UTF_8),data)).equalsIgnoreCase(Numeric.cleanHexPrefix(wallet));
        } catch(Exception ignored) { return false; }
    }
    public Login login(String id,String signature) {
        String wallet=consume(id,signature,"login","public-login");
        return store.capacity("accounts-capacity",()->loginWallet(wallet));
    }
    private Login loginWallet(String wallet) {
        if(db.sql("SELECT count(*) FROM developer_keys WHERE kind='session' AND revoked=FALSE AND expires>?").param(DeveloperStore.now()).query(Integer.class).single()>=10000)
            throw new DeveloperApiException(503,"ACCOUNT_CAPACITY","Developer sign-in capacity reached; try again later.");
        String tenant="developer:"+DeveloperStore.hash(wallet),token="mnd_login_"+store.secret();
        var scopes=new java.util.TreeSet<>(DeveloperApiFilter.APPLICATION_SCOPES);scopes.add("keys:manage");
        long expires=DeveloperStore.now()+3600;
        insertKey(tenant,"Wallet sign-in",Set.copyOf(scopes),"session",expires,token,null);
        return new Login(token,Keys.toChecksumAddress(wallet),expires,List.copyOf(scopes));
    }
    private KeyView insertKey(String tenant,String name,Set<String> scopes,String kind,long expires,String token,String requestHash) {
        String id=DeveloperStore.id();long now=DeveloperStore.now();
        db.sql("INSERT INTO developer_keys(id,tenant,name,token_hash,scopes,kind,created_at,expires,request_hash) VALUES(?,?,?,?,?,?,?,?,?)")
                .params(id,tenant,name,DeveloperStore.hash(token),store.encode(scopes.stream().sorted().toList()),kind,now,expires,requestHash).update();
        return new KeyView(id,name,scopes.stream().sorted().toList(),kind,now,expires,false);
    }
    public synchronized CreatedKey createKey(String tenant,String name,Set<String> scopes,int days,String idempotencyKey) {
        return store.capacity("keys-capacity",()->createKeyLocked(tenant,name,scopes,days,idempotencyKey));
    }
    private CreatedKey createKeyLocked(String tenant,String name,Set<String> scopes,int days,String idempotencyKey) {
        if(name==null || name.isBlank() || name.length()>80 || name.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Key name must contain 1–80 printable characters.");
        if(scopes==null || scopes.isEmpty() || !DeveloperApiFilter.APPLICATION_SCOPES.containsAll(scopes)) throw new IllegalArgumentException("Choose supported application scopes; application keys cannot manage other credentials.");
        if(days<1 || days>90) throw new IllegalArgumentException("Key expiry must be 1–90 days.");
        if(idempotencyKey==null || !idempotencyKey.matches("[A-Za-z0-9._:-]{8,128}")) throw new DeveloperApiException(400,"IDEMPOTENCY_REQUIRED","Supply an Idempotency-Key of 8–128 permitted characters.");
        if(db.sql("SELECT COUNT(*) FROM developer_key_tombstones WHERE tenant=? AND request_hash=?").params(tenant,DeveloperStore.hash(idempotencyKey)).query(Integer.class).single()>0)
            throw new DeveloperApiException(409,"KEY_ALREADY_CREATED","This key-creation request has expired; its one-time secret cannot be retrieved or recreated.");
        if(db.sql("SELECT count(*) FROM developer_keys WHERE tenant=? AND kind='application' AND revoked=FALSE AND expires>?").params(tenant,DeveloperStore.now()).query(Integer.class).single()>=20)
            throw new DeveloperApiException(409,"KEY_CAPACITY","Revoke an existing key before creating another.");
        String token="mnd_sbx_"+store.secret();
        try { return new CreatedKey(token,insertKey(tenant,name,scopes,"application",DeveloperStore.now()+days*86400L,token,DeveloperStore.hash(idempotencyKey))); }
        catch(DuplicateKeyException e) { throw new DeveloperApiException(409,"KEY_ALREADY_CREATED","This key request was already admitted. Secrets are shown once; list and revoke the key if the original response was lost."); }
    }
    public List<KeyView> keys(String tenant,long offset,int limit) {
        return db.sql("SELECT * FROM developer_keys WHERE tenant=? AND kind='application' ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?")
                .params(tenant,limit,offset).query((r,n)->new KeyView(r.getString("id"),r.getString("name"),List.of(store.decode(r.getString("scopes"),String[].class)),r.getString("kind"),r.getLong("created_at"),r.getLong("expires"),r.getBoolean("revoked"))).list();
    }
    public Map<String,Object> revoke(String tenant,String id) {
        if(db.sql("UPDATE developer_keys SET revoked=TRUE,revoked_at=? WHERE tenant=? AND id=? AND kind='application'").params(DeveloperStore.now(),tenant,id).update()!=1) throw DeveloperApiException.notFound();
        return Map.of("id",id,"revoked",true);
    }
    public Map<String,Object> logout(String tenant,String digest) {
        db.sql("UPDATE developer_keys SET revoked=TRUE WHERE tenant=? AND token_hash=? AND kind='session'").params(tenant,digest).update();
        return Map.of("signedOut",true);
    }
    public Challenge fundingChallenge(DeveloperApiFilter.Principal p,String wallet) {
        requireGuest(p);external(wallet);return challenge(wallet,"funding",p.tenant());
    }
    private void requireGuest(DeveloperApiFilter.Principal p) {
        p.require("sandbox:fund");fork();
        if(!fundingEnabled()) throw new DeveloperApiException(503,"FUNDING_DISABLED","Disposable fork funding is disabled.");
        if(p.sessionId()==null) throw new DeveloperApiException(403,"SANDBOX_SESSION_REQUIRED","Funding requires a policy-locked sandbox session.");
    }
    private void external(String wallet) {
        wallet=address(wallet);
        String solver=Credentials.create(props.orders().solverKey()).getAddress();
        if(wallet.equalsIgnoreCase(chain.wallet()) || wallet.equalsIgnoreCase(solver)) throw new IllegalArgumentException("The shared demo and solver wallets cannot receive session funding.");
    }
    public synchronized Object fund(DeveloperApiFilter.Principal p,String challengeId,String signature) {
        requireGuest(p);
        String wallet=consume(challengeId,signature,"funding",p.tenant());external(wallet);
        try {
            if(!chain.web3j().ethChainId().send().getChainId().equals(BigInteger.valueOf(31337))) throw new IllegalStateException("RPC is not the private sandbox chain.");
        } catch(java.io.IOException e) { throw new IllegalStateException("Private fork RPC unavailable."); }
        long forkBlock=chain.forkBlock();
        String token=props.tokens().get("WBNB").address();
        if(forkBlock<=0 || "0x".equals(chain.code(token))) throw new DeveloperApiException(503,"FORK_NOT_READY","Funding requires an actual BSC fork with the configured wrapped token deployed.");
        store.admitFunding(p.sessionId(),wallet,forkBlock);
        try {
            BigInteger bnb=BigInteger.TEN.pow(17),wrapped=BigInteger.TEN.pow(16).multiply(BigInteger.TWO);
            BigInteger before=wrappedBalance(token,wallet);
            Chain recipient=chain.as(wallet);
            BigInteger topup=bnb.subtract(recipient.nativeBalance()).max(BigInteger.ZERO);
            String faucet="0x"+store.secret().substring(0,40);
            chain.anvil("anvil_setBalance",VoidResponse.class,faucet,Numeric.toHexStringWithPrefix(bnb.multiply(BigInteger.TWO)));
            Chain source=chain.as(faucet);
            var hashes=new java.util.ArrayList<String>();
            if(topup.signum()>0) hashes.add(source.send(wallet,"0x",topup).getTransactionHash());
            var deposit=source.send(token,"0xd0e30db0",wrapped);
            String transfer=FunctionEncoder.encode(new Function("transfer",List.of(new Address(wallet),new Uint256(wrapped)),List.of()));
            var sent=source.send(token,transfer);
            if(wrappedBalance(token,wallet).subtract(before).compareTo(wrapped)<0) throw new IllegalStateException("Wrapped token funding did not arrive.");
            hashes.add(deposit.getTransactionHash());hashes.add(sent.getTransactionHash());
            Map<String,Object> result=new LinkedHashMap<>();result.put("status","FUNDED");result.put("wallet",Keys.toChecksumAddress(wallet));
            result.put("chainId",31337);result.put("forkBlock",forkBlock);result.put("nativeBalance",new WalletProperties.Token(null,18).format(recipient.nativeBalance()));result.put("wrappedAmount","0.02");
            result.put("transactionHashes",hashes);
            db.sql("UPDATE sandbox_funding SET status='FUNDED',result=? WHERE session_id=?").params(store.encode(result),p.sessionId()).update();
            return result;
        } catch(Exception e) {
            db.sql("UPDATE sandbox_funding SET status='UNKNOWN' WHERE session_id=?").param(p.sessionId()).update();
            throw new DeveloperApiException(502,"FUNDING_UNKNOWN","Funding outcome is uncertain. Inspect wallet balances; this admission will not be retried automatically.");
        }
    }
    private BigInteger wrappedBalance(String token,String wallet) {
        var fn=new Function("balanceOf",List.of(new Address(wallet)),List.of(new TypeReference<Uint256>(){}));
        return chain.call(token,fn).map(values->(BigInteger)values.get(0).getValue())
                .orElseThrow(()->new IllegalStateException("Wrapped-token balance unavailable."));
    }
    public Object funding(DeveloperApiFilter.Principal p) {
        requireGuest(p);
        return db.sql("SELECT wallet,status,result,fork_block FROM sandbox_funding WHERE session_id=?").param(p.sessionId())
                .query((r,n)->chain.forkBlock()!=r.getLong("fork_block") ? Map.of("wallet",r.getString("wallet"),"status","RESET","chainId",31337)
                        : r.getString("result")!=null ? store.decode(r.getString("result"),Object.class) : Map.of("wallet",r.getString("wallet"),"status",r.getString("status"),"chainId",31337))
                .optional().orElse(Map.of("status","NOT_REQUESTED","chainId",31337));
    }
}
