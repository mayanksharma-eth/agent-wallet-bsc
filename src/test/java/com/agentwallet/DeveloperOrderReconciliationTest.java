package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.web3j.protocol.core.methods.response.EthBlock;

class DeveloperOrderReconciliationTest {
    DeveloperOrdersTest base;DeveloperOrderReconciliation reconciler;long id;
    @BeforeEach void setup() throws Exception {
        base=new DeveloperOrdersTest();base.setup();id=base.draft();base.authorize(id);base.activate(id);
        var coordination=mock(DeveloperCoordination.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(coordination.locked(anyString(),anyString(),any())).thenAnswer(c->c.<java.util.function.Supplier<?>>getArgument(2).get());
        var canonical=new DeveloperReconciliation(base.developer,base.db,base.chain,TestProps.props(),coordination,true,1);
        reconciler=new DeveloperOrderReconciliation(base.rows,base.developer,base.service,base.original,base.chain,coordination,canonical,base.db);
        clearInvocations(base.recipient,base.solver);
    }
    void block(long timestamp) throws Exception {
        var value=new EthBlock.Block();value.setHash("0x"+"a".repeat(64));value.setTimestamp("0x"+Long.toHexString(timestamp));var response=new EthBlock();response.setResult(value);
        when(base.rpc.ethGetBlockByNumber(any(),eq(false))).thenAnswer(c->base.request(response));
    }
    @Test void unconfirmedOrMissingSettlementNeverReopensOrReleases() throws Exception {
        var row=base.rows.get("tenant_a",id);base.rows.move(row,List.of("OPEN"),"UNKNOWN",null,null,"uncertain",false);block(DeveloperStore.now());
        reconciler.inspect("tenant_a",id);
        assertThat(base.rows.get("tenant_a",id).status()).isEqualTo("UNKNOWN");assertThat(base.developer.reservation("tenant_a","order:"+id).get("state")).isEqualTo("HELD");
        verifyNoInteractions(base.recipient,base.solver);
        assertThatThrownBy(()->reconciler.inspect("tenant_b",id)).isInstanceOf(DeveloperApiException.class);
    }
    @Test void confirmedExpiryWithCompleteEmptyHistoryReleasesWithoutSending() throws Exception {
        var row=base.rows.get("tenant_a",id);base.rows.move(row,List.of("OPEN"),"UNKNOWN",null,null,"uncertain",false);block(row.order().deadline()+1);
        reconciler.inspect("tenant_a",id);
        assertThat(base.rows.get("tenant_a",id).status()).isEqualTo("EXPIRED");assertThat(base.developer.reservation("tenant_a","order:"+id).get("state")).isEqualTo("RELEASED");
        verifyNoInteractions(base.recipient,base.solver);
    }
    @Test void unavailableHistoryAndForkResetPreserveTheHold() throws Exception {
        var row=base.rows.get("tenant_a",id);base.rows.move(row,List.of("OPEN"),"UNKNOWN",null,null,"uncertain",false);
        when(base.rpc.ethGetLogs(any())).thenThrow(new IllegalStateException());reconciler.inspect("tenant_a",id);
        when(base.chain.forkBlock()).thenReturn(124L);reconciler.inspect("tenant_a",id);
        assertThat(base.rows.get("tenant_a",id).status()).isEqualTo("UNKNOWN");assertThat(base.developer.reservation("tenant_a","order:"+id).get("state")).isEqualTo("HELD");verifyNoInteractions(base.recipient,base.solver);
    }
}
