package com.agentwallet;

import java.time.Duration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Separate JVM used by the shared-database coordination interoperability test. */
public class CoordinationProcessWorker {
    public static void main(String[] args) throws Exception {
        var source=new DriverManagerDataSource(args[0],"sa","");var db=JdbcClient.create(source);
        var coordination=new DeveloperCoordination(source);
        db.sql("INSERT INTO coord_ready(id) VALUES(?)").param(args[2]).update();
        long until=System.nanoTime()+Duration.ofSeconds(15).toNanos();
        while(db.sql("SELECT COUNT(*) FROM coord_ready").query(Integer.class).single()<2) {
            if(System.nanoTime()>until)throw new IllegalStateException("Other process did not start");Thread.sleep(20);
        }
        if(args[1].equals("mutex")) {
            for(int i=0;i<3;i++) coordination.locked("wallet","same-wallet",()->{
                db.sql("UPDATE coord_test SET active=active+1").update();
                if(db.sql("SELECT active FROM coord_test").query(Integer.class).single()!=1)throw new IllegalStateException("Processes overlapped");
                try {Thread.sleep(120);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);}
                db.sql("UPDATE coord_test SET active=active-1,completed=completed+1").update();return null;
            });
        } else {
            int admitted=0;for(int i=0;i<10;i++)if(coordination.rate("tenant","same-tenant",7,System.currentTimeMillis()))admitted++;
            System.out.println("admitted="+admitted);
        }
    }
}
