package com.agentwallet;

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

    @Bean
    Web3j web3j(WalletProperties props) {
        return Web3j.build(new HttpService(props.rpcUrl()));
    }

    @Bean
    Credentials credentials(WalletProperties props) {
        return Credentials.create(props.privateKey());
    }

    /** Exposes the @Tool methods as MCP tools over SSE (spring.ai.mcp.server.*). */
    @Bean
    ToolCallbackProvider walletTools(WalletTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
}
