package com.agentwallet;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/** Shared-database mutexes. No TTL takeover can overlap a still-running financial operation. */
@Component
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
class DeveloperCoordination {
    private final DataSource source;
    private final ThreadLocal<Map<String,Integer>> held=ThreadLocal.withInitial(HashMap::new);
    DeveloperCoordination(DataSource source) {this.source=source;}

    <T> T locked(String namespace,String subject,Supplier<T> work) {
        String key=namespace+":"+DeveloperStore.hash(subject);
        if(key.length()>96)throw new IllegalArgumentException("Invalid coordination namespace.");
        var owned=held.get();
        if(owned.containsKey(key))return work.get();
        // This connection is never bound to Spring's transaction context. Admission and
        // transaction-hash journals on other connections must commit before any RPC send.
        try(Connection connection=source.getConnection()) {
            connection.setAutoCommit(true);
            try(var insert=connection.prepareStatement("INSERT INTO developer_coordination(lock_key) VALUES(?)")) {
                insert.setString(1,key);insert.executeUpdate();
            } catch(SQLException duplicate) {if(!"23505".equals(duplicate.getSQLState()))throw duplicate;}
            connection.setAutoCommit(false);
            try(var lock=connection.prepareStatement("SELECT lock_key FROM developer_coordination WHERE lock_key=? FOR UPDATE")) {
                lock.setString(1,key);lock.setQueryTimeout(3);
                try(var result=lock.executeQuery()) {if(!result.next())throw new SQLException("Missing coordination row");}
                owned.put(key,1);
                try {return work.get();}
                finally {owned.remove(key);if(owned.isEmpty())held.remove();connection.rollback();}
            }
        } catch(SQLException unavailable) {
            throw new DeveloperApiException(409,"RESOURCE_BUSY","Another process holds this resource, or coordination is unavailable. Retrieve its state before retrying.");
        }
    }
    boolean rate(String category,String subject,int maximum,long nowMillis) {
        if(maximum<1)throw new IllegalArgumentException("Invalid rate limit.");
        String digest=DeveloperStore.hash(category+":"+subject);
        // A bounded shard set avoids keeping a mutex row for every visitor address.
        return locked("quota",Integer.toString((digest.hashCode()&0x7fffffff)%256),()->{
            try(Connection connection=source.getConnection()) {
                connection.setAutoCommit(false);
                try(var count=connection.prepareStatement("SELECT COUNT(*) FROM developer_rate_events WHERE subject_hash=? AND admitted_at>?")) {
                    count.setString(1,digest);count.setLong(2,nowMillis-60000);
                    try(var result=count.executeQuery()) {result.next();if(result.getInt(1)>=maximum){connection.rollback();return false;}}
                }
                try(var insert=connection.prepareStatement("INSERT INTO developer_rate_events(id,subject_hash,admitted_at) VALUES(?,?,?)")) {
                    insert.setString(1,DeveloperStore.id());insert.setString(2,digest);insert.setLong(3,nowMillis);insert.executeUpdate();
                }
                connection.commit();return true;
            } catch(SQLException unavailable) {throw new DeveloperApiException(503,"RATE_STORE_UNAVAILABLE","Shared rate admission is unavailable.");}
        });
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    void pruneRates() {
        try(Connection connection=source.getConnection();var delete=connection.prepareStatement("DELETE FROM developer_rate_events WHERE admitted_at<?")) {
            delete.setLong(1,System.currentTimeMillis()-180000);delete.executeUpdate();
        } catch(SQLException unavailable) { /* Fail closed at admission; cleanup is retried without logging subjects. */ }
    }
}
