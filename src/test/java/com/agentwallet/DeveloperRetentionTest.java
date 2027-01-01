package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeveloperRetentionTest {
    DeveloperApiTest base;DeveloperRetention retention;
    @BeforeEach void setup() throws Exception {
        base=new DeveloperApiTest();base.setup();retention=new DeveloperRetention(base.db,base.store,new DeveloperCoordination(base.manager.getDataSource()),base.manager,true,1);
    }
    @Test void terminalPayloadExpiresButFinancialNonceAndIdempotencyFencesRemain() throws Exception {
        String id=base.draft(base.policy());String signature=base.authorize(id);var row=base.store.intent("tenant_a",id);base.store.start(row);
        var evidence=new ExecutionEvidence(31337);var fixture=new DeveloperReconciliationTest();fixture.base=base;var receipt=fixture.receipt();evidence.submitted(receipt.getTransactionHash(),row.wallet(),TestProps.WBNB,"0xd0e30db0");evidence.mined(receipt);
        base.store.finish(row,"FILLED",Map.of("chainEvidence",evidence.snapshot()));
        long now=DeveloperStore.now(),old=now-2*86400L;
        base.db.sql("UPDATE developer_intents SET completed_at=? WHERE id=?").params(old,id).update();
        base.store.idempotent("tenant_a","/v1/intents/"+id+"/execute","old-retained-key",Map.of(),()->Map.of("id",id));
        base.db.sql("UPDATE developer_idempotency SET created_at=?").param(old).update();
        assertThat(retention.run(now)).isEqualTo(1);
        assertThatThrownBy(()->base.store.intent("tenant_a",id)).isInstanceOfSatisfying(DeveloperApiException.class,e->assertThat(e.status).isEqualTo(410));
        assertThat(base.store.developerIntent(id)).isTrue();
        assertThatThrownBy(()->base.wallet.execute(row.draft().intent(),signature,row.wallet())).isInstanceOf(DeveloperApiException.class);
        assertThatThrownBy(()->base.store.idempotent("tenant_a","/v1/intents/"+id+"/execute","old-retained-key",Map.of(),()->{throw new AssertionError("replayed mutation");}))
                .isInstanceOfSatisfying(DeveloperApiException.class,e->assertThat(e.code).isEqualTo("IDEMPOTENCY_EXPIRED"));
        assertThat(base.store.admission(row).get("state")).isEqualTo("COMMITTED");
    }
    @Test void unknownHoldsAndInProgressKeysAreNeverPruned() throws Exception {
        String id=base.draft(base.policy());base.authorize(id);var row=base.store.intent("tenant_a",id);base.store.start(row);base.store.finish(row,"UNKNOWN",Map.of("message","Uncertain"));
        base.db.sql("UPDATE developer_intents SET completed_at=?,created_at=? WHERE id=?").params(1,1,id).update();
        assertThatThrownBy(()->base.store.idempotent("tenant_a","/v1/execute","uncertain-key",Map.of(),()->{throw new IllegalStateException("timeout");})).isInstanceOf(IllegalStateException.class);
        base.db.sql("UPDATE developer_idempotency SET created_at=1").update();retention.run(DeveloperStore.now());
        assertThat(base.store.intent("tenant_a",id).status()).isEqualTo("UNKNOWN");assertThat(base.store.admission(row).get("state")).isEqualTo("HELD");
        assertThatThrownBy(()->base.store.idempotent("tenant_a","/v1/execute","uncertain-key",Map.of(),()->{throw new AssertionError();}))
                .isInstanceOfSatisfying(DeveloperApiException.class,e->assertThat(e.code).isEqualTo("REQUEST_IN_PROGRESS"));
    }
    @Test void successfulFundingCanLoseItsPayloadWithoutReopeningEitherAdmissionFence() {
        base.store.admitFunding("old-session","0x1111111111111111111111111111111111111111",123);
        base.db.sql("UPDATE sandbox_funding SET status='FUNDED',created_at=1,result='{}'").update();retention.run(DeveloperStore.now());
        assertThat(base.db.sql("SELECT COUNT(*) FROM sandbox_funding").query(Integer.class).single()).isZero();
        assertThatThrownBy(()->base.store.admitFunding("new-session","0x1111111111111111111111111111111111111111",123))
                .isInstanceOfSatisfying(DeveloperApiException.class,e->assertThat(e.code).isEqualTo("ALREADY_FUNDED"));
        assertThatThrownBy(()->base.store.admitFunding("old-session","0x2222222222222222222222222222222222222222",124)).isInstanceOf(DeveloperApiException.class);
    }
    @Test void aCommittedRecordWithoutCompleteFinancialEvidenceIsRetained() throws Exception {
        String id=base.draft(base.policy());base.authorize(id);var row=base.store.intent("tenant_a",id);base.store.start(row);base.store.finish(row,"FILLED",Map.of("message","Legacy evidence missing"));
        base.db.sql("UPDATE developer_intents SET completed_at=1 WHERE id=?").param(id).update();
        assertThat(retention.run(DeveloperStore.now())).isZero();assertThat(base.store.intent("tenant_a",id).status()).isEqualTo("FILLED");
    }
    @Test void discardedSafeDraftExpiresWithItsMetadataButKeepsTheNonceFence() throws Exception {
        var fixture=new SafeServiceTest();fixture.setup();var row=fixture.base.store.intent("tenant_a",fixture.id);
        fixture.base.store.safeFinish(row,"CANCELLED",Map.of("message","Discarded before owner authorization"));
        fixture.base.db.sql("UPDATE developer_intents SET completed_at=1 WHERE id=?").param(fixture.id).update();
        var pruner=new DeveloperRetention(fixture.base.db,fixture.base.store,new DeveloperCoordination(fixture.base.manager.getDataSource()),fixture.base.manager,true,1);
        assertThat(pruner.run(DeveloperStore.now())).isEqualTo(1);
        assertThat(fixture.base.db.sql("SELECT COUNT(*) FROM developer_safe_intents").query(Integer.class).single()).isZero();assertThat(fixture.base.store.developerIntent(fixture.id)).isTrue();
    }
    @Test void retiredKeyCreationRequestCannotIssueAnotherSecret() {
        var access=new DeveloperAccess(base.store,base.db,base.chain,TestProps.props(),"https://demo.mandate.fund",false);
        var key=access.createKey("tenant_a","Old key",java.util.Set.of("policies:read"),1,"permanent-creation-request");
        base.db.sql("UPDATE developer_keys SET expires=1 WHERE id=?").param(key.key().id()).update();retention.run(DeveloperStore.now());
        assertThat(base.db.sql("SELECT COUNT(*) FROM developer_keys WHERE id=?").param(key.key().id()).query(Integer.class).single()).isZero();
        assertThatThrownBy(()->access.createKey("tenant_a","Old key",java.util.Set.of("policies:read"),1,"permanent-creation-request"))
                .isInstanceOfSatisfying(DeveloperApiException.class,e->assertThat(e.code).isEqualTo("KEY_ALREADY_CREATED"));
    }
}
