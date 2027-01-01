package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Files;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.h2.tools.Server;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class DeveloperCoordinationTest {
    @Test void slidingWindowAndNamespacesAreSharedAcrossInstances() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var a=new DeveloperCoordination(ds);var b=new DeveloperCoordination(ds);
        assertThat(a.rate("tenant","same",2,1000)).isTrue();assertThat(b.rate("tenant","same",2,2000)).isTrue();
        assertThat(a.rate("tenant","same",2,60000)).isFalse();
        assertThat(b.rate("tenant","same",2,61000)).isTrue();
        assertThat(a.rate("anonymous","same",2,61000)).isTrue();
        a.pruneRates();assertThat(JdbcClient.create(ds).sql("SELECT COUNT(*) FROM developer_rate_events").query(Integer.class).single()).isZero();
    }
    @Test void nestedMutexNeverRollsBackDurableWorkAndAnotherConnectionObservesIt() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);var db=JdbcClient.create(ds);
        db.sql("CREATE TABLE durable_admission(id INT PRIMARY KEY)").update();var mutex=new DeveloperCoordination(ds);
        mutex.locked("wallet","wallet",()->{
            db.sql("INSERT INTO durable_admission(id) VALUES(1)").update();
            assertThat(JdbcClient.create(ds).sql("SELECT COUNT(*) FROM durable_admission").query(Integer.class).single()).isEqualTo(1);
            return mutex.locked("wallet","wallet",()->"nested");
        });
        assertThat(db.sql("SELECT COUNT(*) FROM durable_admission").query(Integer.class).single()).isEqualTo(1);
    }
    @Test void twoIndependentJvmsSerializeTheSameWalletAndShareQuota() throws Exception {
        var server=Server.createTcpServer("-tcpPort","0","-tcpDaemon","-ifNotExists").start();
        try {
            for(String mode:new String[]{"mutex","quota"}) {
                String url="jdbc:h2:tcp://localhost:"+server.getPort()+"/mem:process_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1";
                var ds=new DriverManagerDataSource(url,"sa","");new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
                var db=JdbcClient.create(ds);db.sql("CREATE TABLE coord_ready(id VARCHAR(64) PRIMARY KEY)").update();
                db.sql("CREATE TABLE coord_test(active INT,completed INT)").update();db.sql("INSERT INTO coord_test VALUES(0,0)").update();
                var directory=Files.createTempDirectory("mandate-process-coordination-");
                var a=child(url,mode,"a",directory.resolve("a.log"));var b=child(url,mode,"b",directory.resolve("b.log"));
                assertThat(a.waitFor(30,TimeUnit.SECONDS)).isTrue();assertThat(b.waitFor(30,TimeUnit.SECONDS)).isTrue();
                assertThat(a.exitValue()).withFailMessage(Files.readString(directory.resolve("a.log"))).isZero();
                assertThat(b.exitValue()).withFailMessage(Files.readString(directory.resolve("b.log"))).isZero();
                if(mode.equals("mutex"))assertThat(db.sql("SELECT completed FROM coord_test").query(Integer.class).single()).isEqualTo(6);
                else assertThat(db.sql("SELECT COUNT(*) FROM developer_rate_events").query(Integer.class).single()).isEqualTo(7);
            }
        } finally {server.stop();}
    }
    private Process child(String url,String mode,String id,java.nio.file.Path output) throws Exception {
        return new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-cp",System.getProperty("java.class.path"),
                CoordinationProcessWorker.class.getName(),url,mode,id).redirectErrorStream(true).redirectOutput(output.toFile()).start();
    }
}
