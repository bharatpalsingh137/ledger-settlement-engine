package com.example.ledger.integration;

import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.AppUser;
import com.example.ledger.domain.LedgerAccount;
import com.example.ledger.domain.UserRole;
import com.example.ledger.dto.TransactionResponse;
import com.example.ledger.reconciliation.ReconciliationService;
import com.example.ledger.repository.AppUserRepository;
import com.example.ledger.repository.LedgerAccountRepository;
import com.example.ledger.service.LedgerCommandService;
import com.example.ledger.service.LedgerTransferService.DepositCommand;
import com.example.ledger.service.LedgerTransferService.TransferCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end tests over the real Spring context, JPA, Flyway-or-Hibernate-created schema and the JWT filter chain.
 * Runs on in-memory H2 by default and on PostgreSQL when the TEST_DB_* variables are set (see src/test/resources).
 */
@SpringBootTest
@AutoConfigureMockMvc
class LedgerIntegrationTest {

    private static final String CURRENCY = "EUR";
    private static final String PASSWORD = "Password123!";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private AppUserRepository userRepository;
    @Autowired
    private LedgerAccountRepository accountRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private LedgerCommandService commandService;
    @Autowired
    private ReconciliationService reconciliationService;

    // ------------------------------------------------------------------ helpers

    private synchronized void ensureSettlementAccount() {
        if (accountRepository.findFirstByAccountTypeAndCurrencyOrderByIdAsc(AccountType.SETTLEMENT, CURRENCY).isEmpty()) {
            accountRepository.save(new LedgerAccount("IT-SETTLEMENT-" + CURRENCY, null, AccountType.SETTLEMENT, CURRENCY));
        }
    }

    private AppUser createUser(String prefix, UserRole role) {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        return userRepository.save(new AppUser(name, name + "@it.local", passwordEncoder.encode(PASSWORD), role));
    }

    private String login(AppUser user) throws Exception {
        MvcResult result = perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("username", user.getUsername(), "password", PASSWORD))),
                null, 200);
        return json(result).get("token").asText();
    }

    private MvcResult perform(MockHttpServletRequestBuilder builder, String token, int expectedStatus) throws Exception {
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return mockMvc.perform(builder).andExpect(status().is(expectedStatus)).andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private MockHttpServletRequestBuilder jsonPost(String url, Object body, String idempotencyKey) throws Exception {
        MockHttpServletRequestBuilder builder = post(url).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return builder;
    }

    private long createWallet(String token) throws Exception {
        MvcResult result = perform(jsonPost("/api/accounts", Map.of("currency", CURRENCY), null), token, 201);
        return json(result).get("id").asLong();
    }

    private BigDecimal balance(String token, long accountId) throws Exception {
        MvcResult result = perform(get("/api/accounts/" + accountId), token, 200);
        return json(result).get("balance").decimalValue();
    }

    private static String key(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    // ------------------------------------------------------------------ scenarios

    @Test
    void fullLifecycleDepositTransferReverseAndReconcile() throws Exception {
        ensureSettlementAccount();
        AppUser alice = createUser("alice", UserRole.ROLE_USER);
        AppUser bob = createUser("bob", UserRole.ROLE_USER);
        AppUser admin = createUser("admin", UserRole.ROLE_ADMIN);
        AppUser auditor = createUser("auditor", UserRole.ROLE_AUDITOR);
        String aliceToken = login(alice);
        String bobToken = login(bob);
        String adminToken = login(admin);
        String auditorToken = login(auditor);

        long aliceWallet = createWallet(aliceToken);
        long bobWallet = createWallet(bobToken);

        // Admin funds Alice's wallet; replaying the same key returns the same transaction with 200.
        String depositKey = key("deposit");
        Map<String, Object> depositBody = Map.of("accountId", aliceWallet, "amount", new BigDecimal("100.00"),
                "description", "initial funding");
        JsonNode deposit = json(perform(jsonPost("/api/settlements/deposit", depositBody, depositKey), adminToken, 201));
        JsonNode depositReplay = json(perform(jsonPost("/api/settlements/deposit", depositBody, depositKey), adminToken, 200));
        assertThat(depositReplay.get("id").asLong()).isEqualTo(deposit.get("id").asLong());
        assertThat(depositReplay.get("idempotentReplay").asBoolean()).isTrue();
        assertThat(balance(aliceToken, aliceWallet)).isEqualByComparingTo("100.00");

        // Alice pays Bob 30 (idempotency key in header); a replay does not move money twice.
        String transferKey = key("transfer");
        Map<String, Object> transferBody = Map.of("sourceAccountId", aliceWallet, "destinationAccountId", bobWallet,
                "amount", new BigDecimal("30.00"), "description", "dinner");
        JsonNode transfer = json(perform(jsonPost("/api/transfers", transferBody, transferKey), aliceToken, 201));
        assertThat(transfer.get("entries")).hasSize(2);
        perform(jsonPost("/api/transfers", transferBody, transferKey), aliceToken, 200);
        assertThat(balance(aliceToken, aliceWallet)).isEqualByComparingTo("70.00");
        assertThat(balance(bobToken, bobWallet)).isEqualByComparingTo("30.00");

        // The same key with a different payload is a conflict.
        Map<String, Object> differentBody = Map.of("sourceAccountId", aliceWallet, "destinationAccountId", bobWallet,
                "amount", new BigDecimal("31.00"));
        JsonNode conflict = json(perform(jsonPost("/api/transfers", differentBody, transferKey), aliceToken, 409));
        assertThat(conflict.get("code").asText()).isEqualTo("DUPLICATE_IDEMPOTENCY_KEY");

        // Business-rule rejections.
        JsonNode insufficient = json(perform(jsonPost("/api/transfers", Map.of("sourceAccountId", aliceWallet,
                "destinationAccountId", bobWallet, "amount", new BigDecimal("500.00")), key("big")), aliceToken, 422));
        assertThat(insufficient.get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        perform(jsonPost("/api/transfers", Map.of("sourceAccountId", aliceWallet, "destinationAccountId", aliceWallet,
                "amount", new BigDecimal("1.00")), key("self")), aliceToken, 400);
        perform(jsonPost("/api/transfers", Map.of("sourceAccountId", aliceWallet, "destinationAccountId", bobWallet,
                "amount", new BigDecimal("1.00")), key("steal")), bobToken, 403);
        perform(jsonPost("/api/transfers", Map.of("sourceAccountId", aliceWallet, "destinationAccountId", bobWallet,
                "amount", new BigDecimal("1.00")), null), aliceToken, 400);
        assertThat(balance(aliceToken, aliceWallet)).isEqualByComparingTo("70.00");

        // Only admins reverse; a reversal restores both balances and is itself idempotent.
        long transferId = transfer.get("id").asLong();
        perform(post("/api/transfers/" + transferId + "/reverse"), aliceToken, 403);
        JsonNode reversal = json(perform(post("/api/transfers/" + transferId + "/reverse"), adminToken, 201));
        assertThat(reversal.get("transactionType").asText()).isEqualTo("REVERSAL");
        assertThat(reversal.get("reversesTransactionId").asLong()).isEqualTo(transferId);
        perform(post("/api/transfers/" + transferId + "/reverse"), adminToken, 200);
        perform(jsonPost("/api/transfers/" + transferId + "/reverse", Map.of("idempotencyKey", key("again")), null),
                adminToken, 400);
        assertThat(balance(aliceToken, aliceWallet)).isEqualByComparingTo("100.00");
        assertThat(balance(bobToken, bobWallet)).isEqualByComparingTo("0.00");

        // Alice's statement: deposit credit, transfer debit, reversal credit.
        JsonNode entries = json(perform(get("/api/accounts/" + aliceWallet + "/entries"), auditorToken, 200));
        assertThat(entries.get("totalElements").asLong()).isEqualTo(3);

        // Reconciliation sees a healthy ledger.
        JsonNode trialBalance = json(perform(get("/api/reconciliation/trial-balance"), auditorToken, 200));
        assertThat(trialBalance.get("balanced").asBoolean()).isTrue();
        JsonNode integrity = json(perform(get("/api/reconciliation/balance-integrity"), adminToken, 200));
        assertThat(integrity.get("consistent").asBoolean()).isTrue();
        perform(get("/api/reconciliation/summary"), aliceToken, 403);
    }

    @Test
    void frozenAccountsCannotTransact() throws Exception {
        ensureSettlementAccount();
        AppUser alice = createUser("alice", UserRole.ROLE_USER);
        AppUser bob = createUser("bob", UserRole.ROLE_USER);
        AppUser admin = createUser("admin", UserRole.ROLE_ADMIN);
        String aliceToken = login(alice);
        String bobToken = login(bob);
        String adminToken = login(admin);
        long aliceWallet = createWallet(aliceToken);
        long bobWallet = createWallet(bobToken);
        perform(jsonPost("/api/settlements/deposit", Map.of("accountId", aliceWallet, "amount", new BigDecimal("10.00")),
                key("fund")), adminToken, 201);

        LedgerAccount frozen = accountRepository.findById(bobWallet).orElseThrow();
        frozen.setStatus(com.example.ledger.domain.AccountStatus.FROZEN);
        accountRepository.save(frozen);

        JsonNode error = json(perform(jsonPost("/api/transfers", Map.of("sourceAccountId", aliceWallet,
                "destinationAccountId", bobWallet, "amount", new BigDecimal("1.00")), key("frozen")), aliceToken, 409));
        assertThat(error.get("code").asText()).isEqualTo("ACCOUNT_NOT_ACTIVE");
        assertThat(balance(aliceToken, aliceWallet)).isEqualByComparingTo("10.00");
    }

    @Test
    void concurrentBidirectionalTransfersConserveMoneyAndStayConsistent() throws Exception {
        ensureSettlementAccount();
        AppUser alice = createUser("alice", UserRole.ROLE_USER);
        AppUser bob = createUser("bob", UserRole.ROLE_USER);
        LedgerAccount walletA = accountRepository.save(new LedgerAccount("IT-A-" + UUID.randomUUID(), alice, AccountType.WALLET, CURRENCY));
        LedgerAccount walletB = accountRepository.save(new LedgerAccount("IT-B-" + UUID.randomUUID(), bob, AccountType.WALLET, CURRENCY));
        commandService.deposit(new DepositCommand(key("seedA"), walletA.getId(), new BigDecimal("1000.00"), CURRENCY, null));
        commandService.deposit(new DepositCommand(key("seedB"), walletB.getId(), new BigDecimal("1000.00"), CURRENCY, null));

        int tasks = 24;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<TransactionResponse>> futures = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            boolean aToB = i % 2 == 0;
            Long from = aToB ? walletA.getId() : walletB.getId();
            Long to = aToB ? walletB.getId() : walletA.getId();
            BigDecimal amount = aToB ? new BigDecimal("1.00") : new BigDecimal("2.00");
            String idempotencyKey = key("conc");
            futures.add(pool.submit(() -> commandService.transfer(
                    new TransferCommand(idempotencyKey, from, to, amount, CURRENCY, "concurrent"))));
        }
        int succeeded = 0;
        for (Future<TransactionResponse> future : futures) {
            try {
                future.get(60, TimeUnit.SECONDS);
                succeeded++;
            } catch (Exception ignored) {
                // A transfer may legitimately lose a serialization race after exhausting its retries.
            }
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        BigDecimal total = accountRepository.findById(walletA.getId()).orElseThrow().getBalance()
                .add(accountRepository.findById(walletB.getId()).orElseThrow().getBalance());
        assertThat(total).isEqualByComparingTo("2000.00");
        assertThat(succeeded).isPositive();
        assertThat(accountRepository.findById(walletA.getId()).orElseThrow().getBalance().signum()).isGreaterThanOrEqualTo(0);
        assertThat(accountRepository.findById(walletB.getId()).orElseThrow().getBalance().signum()).isGreaterThanOrEqualTo(0);
        assertThat(reconciliationService.trialBalance().balanced()).isTrue();
        assertThat(reconciliationService.balanceIntegrity().consistent()).isTrue();
    }
}
