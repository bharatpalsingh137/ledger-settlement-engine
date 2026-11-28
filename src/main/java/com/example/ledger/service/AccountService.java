package com.example.ledger.service;

import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.AppUser;
import com.example.ledger.domain.LedgerAccount;
import com.example.ledger.dto.AccountResponse;
import com.example.ledger.dto.CreateAccountRequest;
import com.example.ledger.dto.EntryResponse;
import com.example.ledger.dto.PageResponse;
import com.example.ledger.exception.DuplicateResourceException;
import com.example.ledger.exception.InvalidTransferException;
import com.example.ledger.exception.ResourceNotFoundException;
import com.example.ledger.repository.AppUserRepository;
import com.example.ledger.repository.LedgerAccountRepository;
import com.example.ledger.repository.LedgerEntryRepository;
import com.example.ledger.security.UserPrincipal;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@Transactional(readOnly = true)
public class AccountService {

    private static final int MAX_PAGE_SIZE = 100;

    private final LedgerAccountRepository accountRepository;
    private final LedgerEntryRepository entryRepository;
    private final AppUserRepository userRepository;

    public AccountService(LedgerAccountRepository accountRepository, LedgerEntryRepository entryRepository,
                          AppUserRepository userRepository) {
        this.accountRepository = accountRepository;
        this.entryRepository = entryRepository;
        this.userRepository = userRepository;
    }

    @Transactional
    public AccountResponse create(UserPrincipal principal, CreateAccountRequest request) {
        String currency = normalizeCurrency(request.currency());
        AccountType type;
        AppUser owner;
        String code;

        if (principal.isAdmin()) {
            type = request.accountType() != null ? request.accountType() : AccountType.WALLET;
            if (request.ownerId() != null) {
                owner = userRepository.findById(request.ownerId())
                        .orElseThrow(() -> new ResourceNotFoundException("User not found: " + request.ownerId()));
            } else if (type == AccountType.WALLET) {
                throw new InvalidTransferException("ownerId is required when creating a WALLET account");
            } else {
                owner = null;
            }
            code = (request.accountCode() == null || request.accountCode().isBlank())
                    ? generateCode(type, owner, currency)
                    : request.accountCode().trim();
        } else {
            if (request.accountType() != null && request.accountType() != AccountType.WALLET) {
                throw new AccessDeniedException("Only administrators can create non-wallet accounts");
            }
            if (request.ownerId() != null && !request.ownerId().equals(principal.getId())) {
                throw new AccessDeniedException("Users can only create wallets for themselves");
            }
            type = AccountType.WALLET;
            owner = userRepository.findById(principal.getId())
                    .orElseThrow(() -> new ResourceNotFoundException("User not found: " + principal.getId()));
            code = generateCode(type, owner, currency);
        }

        if (accountRepository.existsByAccountCode(code)) {
            throw new DuplicateResourceException("Account code already exists: " + code);
        }
        LedgerAccount saved = accountRepository.save(new LedgerAccount(code, owner, type, currency));
        return AccountResponse.from(saved);
    }

    public AccountResponse get(UserPrincipal principal, Long accountId) {
        LedgerAccount account = load(accountId);
        assertCanView(principal, account);
        return AccountResponse.from(account);
    }

    public List<AccountResponse> list(UserPrincipal principal) {
        List<LedgerAccount> accounts = (principal.isAdmin() || principal.isAuditor())
                ? accountRepository.findAllByOrderByIdAsc()
                : accountRepository.findByOwnerIdOrderByIdAsc(principal.getId());
        return accounts.stream().map(AccountResponse::from).toList();
    }

    public PageResponse<EntryResponse> entries(UserPrincipal principal, Long accountId, int page, int size) {
        LedgerAccount account = load(accountId);
        assertCanView(principal, account);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        PageRequest pageable = PageRequest.of(Math.max(page, 0), safeSize,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id")));
        return PageResponse.from(entryRepository.findByAccountId(accountId, pageable).map(EntryResponse::from));
    }

    /** ROLE_ADMIN may debit any account; ROLE_USER only accounts they own. */
    public void assertCanTransferFrom(UserPrincipal principal, Long sourceAccountId) {
        if (principal.isAdmin()) {
            return;
        }
        if (sourceAccountId == null) {
            throw new InvalidTransferException("sourceAccountId is required");
        }
        LedgerAccount account = load(sourceAccountId);
        if (account.getOwner() == null || !account.getOwner().getId().equals(principal.getId())) {
            throw new AccessDeniedException("You can only transfer from your own accounts");
        }
    }

    private LedgerAccount load(Long accountId) {
        return accountRepository.findById(accountId)
                .orElseThrow(() -> new ResourceNotFoundException("Ledger account not found: " + accountId));
    }

    private void assertCanView(UserPrincipal principal, LedgerAccount account) {
        if (principal.isAdmin() || principal.isAuditor()) {
            return;
        }
        if (account.getOwner() == null || !account.getOwner().getId().equals(principal.getId())) {
            throw new AccessDeniedException("You do not have access to this account");
        }
    }

    private static String normalizeCurrency(String raw) {
        String currency = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        try {
            Currency.getInstance(currency);
        } catch (IllegalArgumentException ex) {
            throw new InvalidTransferException("Unknown ISO 4217 currency code: " + raw);
        }
        return currency;
    }

    private static String generateCode(AccountType type, AppUser owner, String currency) {
        String suffix = UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        if (type == AccountType.WALLET && owner != null) {
            return "WLT-" + owner.getUsername().toUpperCase(Locale.ROOT) + "-" + currency + "-" + suffix;
        }
        return "SYS-" + type.name() + "-" + currency + "-" + suffix;
    }
}
