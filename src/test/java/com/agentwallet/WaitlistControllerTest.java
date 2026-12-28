package com.agentwallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentwallet.WaitlistController.JoinRequest;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;

/** Against a local stand-in for Resend: one contact and one email per address, however often it is sent in. */
class WaitlistControllerTest {

    private final List<String> asked = new CopyOnWriteArrayList<>();
    private int status = 200;
    private int visitor;
    private HttpServer server;
    private WaitlistController waitlist;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            x.getRequestBody().readAllBytes();
            asked.add(x.getRequestURI().getPath());
            x.sendResponseHeaders(status, -1);
            x.close();
        });
        server.start();
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(db);
        waitlist = new WaitlistController(new Store(JdbcClient.create(db)), "http://127.0.0.1:" + server.getAddress().getPort(), "key", "a@b.co");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void anAddressIsAddedAndMailedOnce() {
        assertThat(join("Me@Fund.com")).isEqualTo(200);
        assertThat(join(" me@fund.com ")).isEqualTo(200);
        assertThat(asked).containsExactly("/contacts", "/emails");
    }

    @Test
    void aFailedSignUpCanBeTriedAgain() {
        status = 500;
        assertThat(join("me@fund.com")).isEqualTo(502);
        status = 200;
        assertThat(join("me@fund.com")).isEqualTo(200);
        assertThat(asked).containsExactly("/contacts", "/contacts", "/emails");
    }

    @Test
    void badAddressesAndFloodsNeverReachResend() {
        for (String bad : new String[] {null, "", "me", "me@fund", "a@b.co,c@d.co", "x <a@b.co>"}) assertThat(join(bad)).as(bad).isEqualTo(400);
        assertThat(asked).isEmpty();
        var one = new MockHttpServletRequest();
        for (int i = 0; i < 3; i++) waitlist.join(new JoinRequest(i + "@fund.com"), one);
        assertThat(waitlist.join(new JoinRequest("4@fund.com"), one).getStatusCode().value()).isEqualTo(429);
    }

    private int join(String email) {
        var http = new MockHttpServletRequest();
        http.setRemoteAddr("10.0.0." + ++visitor);
        return waitlist.join(new JoinRequest(email), http).getStatusCode().value();
    }
}
