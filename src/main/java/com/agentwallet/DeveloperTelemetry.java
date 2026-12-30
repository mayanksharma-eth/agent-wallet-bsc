package com.agentwallet;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Opt-in aggregate funnel counters. Accepts names only, never financial or authorization payloads. */
@Component
public class DeveloperTelemetry {
    static final Set<String> BROWSER_EVENTS=Set.of("landing_page_view","policy_playground_started","developer_mode_opened","sdk_example_copied","api_access_requested");
    private final JdbcClient db;
    private final boolean enabled;
    public DeveloperTelemetry(JdbcClient db,@Value("${mandate.analytics-enabled:false}") boolean enabled) { this.db=db; this.enabled=enabled; }
    static String day() { return LocalDate.now(ZoneOffset.UTC).toString(); }
    boolean enabled() { return enabled; }
    void browser(String name) {
        if(!BROWSER_EVENTS.contains(name)) throw new IllegalArgumentException("Unsupported analytics event.");
        count(name,"browser");
    }
    void count(String name,String source) {
        if(!enabled) return;
        String day=day();
        int updated=db.sql("UPDATE developer_event_counts SET total=total+1 WHERE bucket_day=? AND event_name=? AND source_kind=?").params(day,name,source).update();
        if(updated==0) {
            try { db.sql("INSERT INTO developer_event_counts(bucket_day,event_name,source_kind,total) VALUES(?,?,?,1)").params(day,name,source).update(); }
            catch(DuplicateKeyException e) { db.sql("UPDATE developer_event_counts SET total=total+1 WHERE bucket_day=? AND event_name=? AND source_kind=?").params(day,name,source).update(); }
        }
    }
    void first(String subject,String event) {
        if(!enabled) return;
        try {
            db.sql("INSERT INTO developer_milestones(subject_hash,event_name,bucket_day) VALUES(?,?,?)").params(DeveloperStore.hash(subject),event,day()).update();
            count(event,"server");
        } catch(DuplicateKeyException ignored) { /* Count only the first milestone for this tenant. */ }
    }
    void request(String tenant) {
        if(!enabled) return;
        String hash=DeveloperStore.hash(tenant);
        var firstDay=db.sql("SELECT bucket_day FROM developer_milestones WHERE subject_hash=? AND event_name='first_external_api_request'").param(hash).query(String.class).optional();
        if(firstDay.isEmpty()) first(tenant,"first_external_api_request");
        else if(!firstDay.get().equals(day())) {
            try {
                db.sql("INSERT INTO developer_milestones(subject_hash,event_name,bucket_day) VALUES(?,?,?)").params(hash,"returning_developer:"+day(),day()).update();
                count("returning_developer","server");
            } catch(DuplicateKeyException ignored) { }
        }
    }
    @Scheduled(fixedDelay=3600000) public void expire() {
        if(!enabled) return;
        String cutoff=LocalDate.now(ZoneOffset.UTC).minusDays(30).toString();
        db.sql("DELETE FROM developer_event_counts WHERE bucket_day<?").param(cutoff).update();
        db.sql("DELETE FROM developer_milestones WHERE bucket_day<?").param(cutoff).update();
    }
}
