package com.example.ledger.security;

import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.AppUser;
import com.example.ledger.domain.LedgerAccount;
import com.example.ledger.domain.UserRole;
import com.example.ledger.repository.AppUserRepository;
import com.example.ledger.repository.LedgerAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** RBAC enforcement through the full filter chain (JWT filter, URL rules, ownership checks). */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityAccessTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private AppUserRepository userRepository;
    @Autowired
    private LedgerAccountRepository accountRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private JwtTokenProvider tokenProvider;
    @Value("${jwt.secret}")
    private String jwtSecret;

    private AppUser alice;
    private AppUser bob;
    private AppUser auditor;
    private AppUser admin;
    private LedgerAccount aliceAccount;
    private String aliceToken;
    private String bobToken;
    private String auditorToken;
    private String adminToken;

    @BeforeEach
    void setUp() {
        alice = createUser("alice", UserRole.ROLE_USER);
        bob = createUser("bob", UserRole.ROLE_USER);
        auditor = createUser("auditor", UserRole.ROLE_AUDITOR);
        admin = createUser("admin", UserRole.ROLE_ADMIN);
        aliceAccount = accountRepository.save(
                new LedgerAccount("SEC-" + UUID.randomUUID(), alice, AccountType.WALLET, "USD"));
        aliceToken = token(alice);
        bobToken = token(bob);
        auditorToken = token(auditor);
        adminToken = token(admin);
    }

    private AppUser createUser(String prefix, UserRole role) {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        return userRepository.save(new AppUser(name, name + "@test.local", passwordEncoder.encode("Password123!"), role));
    }

    private String token(AppUser user) {
        return tokenProvider.generateToken(user.getUsername(), List.of(user.getRole().name()));
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    // ------------------------------------------------------------------ authentication

    @Test
    void requestWithoutTokenIsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/accounts/" + aliceAccount.getId()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void malformedTokenIsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/accounts/" + aliceAccount.getId()).header("Authorization", "Bearer not.a.jwt"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void expiredTokenIsUnauthorized() throws Exception {
        String expired = new JwtTokenProvider(jwtSecret, -5_000)
                .generateToken(alice.getUsername(), List.of("ROLE_USER"));
        mockMvc.perform(get("/api/accounts/" + aliceAccount.getId()).header("Authorization", bearer(expired)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tokenForUnknownUserIsUnauthorized() throws Exception {
        String ghost = tokenProvider.generateToken("ghost-" + UUID.randomUUID(), List.of("ROLE_ADMIN"));
        mockMvc.perform(get("/api/accounts/" + aliceAccount.getId()).header("Authorization", bearer(ghost)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void healthEndpointIsPublic() throws Exception {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    // ------------------------------------------------------------------ account visibility

    @Test
    void ownerAuditorAndAdminCanReadAnAccount() throws Exception {
        for (String token : List.of(aliceToken, auditorToken, adminToken)) {
            mockMvc.perform(get("/api/accounts/" + aliceAccount.getId()).header("Authorization", bearer(token)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(aliceAccount.getId()));
            mockMvc.perform(get("/api/accounts/" + aliceAccount.getId() + "/entries").header("Authorization", bearer(token)))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void userCannotReadAnotherUsersAccount() throws Exception {
        mockMvc.perform(get("/api/accounts/" + aliceAccount.getId()).header("Authorization", bearer(bobToken)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        mockMvc.perform(get("/api/accounts/" + aliceAccount.getId() + "/entries").header("Authorization", bearer(bobToken)))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownAccountIsNotFound() throws Exception {
        mockMvc.perform(get("/api/accounts/987654321").header("Authorization", bearer(adminToken)))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ reconciliation

    @Test
    void reconciliationIsRestrictedToAuditorAndAdmin() throws Exception {
        for (String path : List.of("/api/reconciliation/summary", "/api/reconciliation/trial-balance",
                "/api/reconciliation/balance-integrity", "/api/reconciliation/anomalies",
                "/api/reconciliation/daily-summary")) {
            mockMvc.perform(get(path).header("Authorization", bearer(aliceToken)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get(path).header("Authorization", bearer(auditorToken)))
                    .andExpect(status().isOk());
            mockMvc.perform(get(path).header("Authorization", bearer(adminToken)))
                    .andExpect(status().isOk());
            mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
    }

    // ------------------------------------------------------------------ admin-only operations

    @Test
    void depositIsAdminOnly() throws Exception {
        String body = "{\"accountId\":" + aliceAccount.getId() + ",\"amount\":10.00}";
        for (String token : List.of(aliceToken, auditorToken)) {
            mockMvc.perform(post("/api/settlements/deposit").header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void reversalIsAdminOnly() throws Exception {
        for (String token : List.of(aliceToken, auditorToken)) {
            mockMvc.perform(post("/api/transfers/1/reverse").header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden());
        }
        mockMvc.perform(post("/api/transfers/987654321/reverse").header("Authorization", bearer(adminToken)))
                .andExpect(status().isNotFound());
    }

    @Test
    void auditorCannotInitiateTransfers() throws Exception {
        String body = "{\"sourceAccountId\":" + aliceAccount.getId() + ",\"destinationAccountId\":1,\"amount\":1.00}";
        mockMvc.perform(post("/api/transfers").header("Authorization", bearer(auditorToken))
                        .header("Idempotency-Key", "audit-key-0001")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
    }

    @Test
    void userCannotTransferFromSomeoneElsesAccount() throws Exception {
        String body = "{\"sourceAccountId\":" + aliceAccount.getId() + ",\"destinationAccountId\":"
                + (aliceAccount.getId() + 1) + ",\"amount\":1.00}";
        mockMvc.perform(post("/api/transfers").header("Authorization", bearer(bobToken))
                        .header("Idempotency-Key", "steal-key-0001")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
    }

    @Test
    void transferWithoutIdempotencyKeyIsABadRequest() throws Exception {
        String body = "{\"sourceAccountId\":" + aliceAccount.getId() + ",\"destinationAccountId\":"
                + (aliceAccount.getId() + 1) + ",\"amount\":1.00}";
        mockMvc.perform(post("/api/transfers").header("Authorization", bearer(aliceToken))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    // ------------------------------------------------------------------ auth endpoints

    @Test
    void registerAndLoginIssueUsableTokens() throws Exception {
        String username = "reg-" + UUID.randomUUID().toString().substring(0, 8);
        String registerBody = "{\"username\":\"" + username + "\",\"email\":\"" + username
                + "@test.local\",\"password\":\"Password123!\"}";
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(registerBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.user.role").value("ROLE_USER"));
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(registerBody))
                .andExpect(status().isConflict());

        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Password123!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"));
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"wrong-password\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"x\",\"email\":\"nope\",\"password\":\"short\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }
}
