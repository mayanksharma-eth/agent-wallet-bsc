package com.agentwallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.web3j.utils.Numeric;

/**
 * Risk check for EIP-712 typed data an agent is asked to sign. Off-chain approvals (ERC-2612 Permit,
 * Permit2) are how most wallet drainers work: one signature, no on-chain approval for the user to see.
 */
@Component
public class SignatureGuard {

    public enum Risk { LOW, MEDIUM, HIGH }

    public record Verdict(Risk risk, List<String> reasons) {}

    /** PancakeSwap's Permit2 on BSC, and the canonical Uniswap Permit2. */
    private static final Set<String> PERMIT2 = Set.of(
            "0x31c2f6fcff4f8759b3bd5bf0e1084a055615c768", "0x000000000022d473030f116ddee9f6b43ac78ba3");
    private static final Set<String> PERMIT_TYPES = Set.of("Permit", "PermitSingle", "PermitBatch",
            "PermitTransferFrom", "PermitBatchTransferFrom", "PermitWitnessTransferFrom", "PermitBatchWitnessTransferFrom");
    /** type(uint160).max, Permit2's "unlimited". ERC-2612's type(uint256).max is above it too. */
    private static final BigInteger UNLIMITED = BigInteger.TWO.pow(160).subtract(BigInteger.ONE);
    private static final long LONG_LIVED_SECONDS = 30L * 24 * 3600;
    private static final BigInteger YEAR_3000 = BigInteger.valueOf(32_503_680_000L);

    private final ObjectMapper json = new ObjectMapper();
    private final WalletProperties props;

    public SignatureGuard(WalletProperties props) {
        this.props = props;
    }

    public Verdict check(String typedData) {
        var high = new ArrayList<String>();
        var medium = new ArrayList<String>();
        var info = new ArrayList<String>();
        try {
            JsonNode td = json.readTree(typedData);
            if (td == null || !td.path("message").isObject()) {
                return new Verdict(Risk.HIGH, List.of("not EIP-712 typed data (no message object); never sign what you cannot read"));
            }
            String type = td.path("primaryType").asText();
            JsonNode domain = td.path("domain");
            String verifyingContract = domain.path("verifyingContract").asText("").toLowerCase();

            if (domain.has("chainId") && !uint(domain.get("chainId")).equals(BigInteger.valueOf(props.chainId()))) {
                high.add("domain chainId " + domain.get("chainId").asText() + " is not this wallet's chain (" + props.chainId() + ")");
            }
            if (type.equals("SwapIntent") && domain.path("name").asText().equals("AgentWallet")) {
                info.add("AgentWallet SwapIntent: authorises one swap, executed only after signature, nonce, policy and simulation checks");
            } else if (PERMIT_TYPES.contains(type) || PERMIT2.contains(verifyingContract)) {
                medium.add(type + " grants token spending rights by signature; there is no on-chain approval to review");
                inspect(td.get("message"), high, medium);
            } else {
                medium.add("unrecognised typed data (" + type + "); confirm the contract and every field before signing");
            }
        } catch (Exception e) {
            return new Verdict(Risk.HIGH, List.of("payload could not be parsed (" + e.getMessage() + "); never sign blind"));
        }
        Risk risk = !high.isEmpty() ? Risk.HIGH : !medium.isEmpty() ? Risk.MEDIUM : Risk.LOW;
        var reasons = new ArrayList<String>(high);
        reasons.addAll(medium);
        reasons.addAll(info);
        return new Verdict(risk, reasons);
    }

    /** Walks the message, including nested details and arrays (PermitBatch). */
    private void inspect(JsonNode node, List<String> high, List<String> medium) {
        if (node.isArray()) {
            node.forEach(n -> inspect(n, high, medium));
            return;
        }
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            JsonNode v = field.getValue();
            switch (field.getKey()) {
                case "spender" -> {
                    if (!knownSpender(v.asText())) high.add("spender " + v.asText() + " is not one of the wallet's DEX routers (" + dexNames() + ")");
                }
                case "amount", "value" -> {
                    if (uint(v).compareTo(UNLIMITED) >= 0) high.add("unlimited " + field.getKey() + " (" + v.asText() + ")");
                }
                case "expiration", "deadline", "sigDeadline" -> {
                    BigInteger at = uint(v);
                    if (at.compareTo(BigInteger.valueOf(Instant.now().getEpochSecond() + LONG_LIVED_SECONDS)) > 0) {
                        String when = at.compareTo(YEAR_3000) >= 0 ? "never" : Instant.ofEpochSecond(at.longValue()).toString();
                        medium.add(field.getKey() + " is more than 30 days away (expires " + when + ")");
                    }
                }
                default -> {
                    if (v.isContainerNode()) inspect(v, high, medium);
                }
            }
        }
    }

    private boolean knownSpender(String address) {
        return props.dexes().stream().anyMatch(d -> d.router().equalsIgnoreCase(address));
    }

    private String dexNames() {
        return String.join(", ", props.dexes().stream().map(WalletProperties.Dex::name).toList());
    }

    private static BigInteger uint(JsonNode n) {
        if (n.isNumber()) return n.bigIntegerValue();
        String s = n.asText().trim();
        return s.startsWith("0x") ? Numeric.toBigInt(s) : new BigInteger(s);
    }
}
