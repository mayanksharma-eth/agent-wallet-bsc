package com.agentwallet;

import java.time.Duration;
import okhttp3.OkHttpClient;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class AgentWalletApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentWalletApplication.class, args);
    }

    /** 60s read timeout: on a fork, the first touch of a pool pulls its storage from the upstream RPC. */
    @Bean
    HttpService rpc(WalletProperties props) {
        return new HttpService(props.rpcUrl(), new OkHttpClient.Builder().readTimeout(Duration.ofSeconds(60)).callTimeout(Duration.ofSeconds(60)).build());
    }

    @Bean
    Web3j web3j(HttpService rpc) {
        return Web3j.build(rpc);
    }

    @Bean
    Credentials credentials(WalletProperties props) {
        return Credentials.create(props.privateKey());
    }

    /** Exposes the @Tool methods as MCP tools over SSE (spring.ai.mcp.server.*). */
    @Bean
    ToolCallbackProvider mcpTools(WalletTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
}
