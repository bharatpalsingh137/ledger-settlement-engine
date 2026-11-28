package com.example.ledger.service;

import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.EntrySide;
import com.example.ledger.domain.LedgerAccount;
import com.example.ledger.domain.LedgerEntry;
import com.example.ledger.domain.LedgerTransaction;
import com.example.ledger.domain.TransactionStatus;
import com.example.ledger.domain.TransactionType;
import com.example.ledger.dto.TransactionResponse;
import com.example.ledger.exception.AccountNotActiveException;
import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.exception.DuplicateIdempotencyKeyException;
import com.example.ledger.exception.InsufficientFundsException;
import com.example.ledger.exception.InvalidTransferException;
import com.example.ledger.exception.ResourceNotFoundException;
import com.example.ledger.repository.LedgerAccountRepository;
import com.example.ledger.repository.LedgerTransactionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.Collection;

/**
 * Core double-entry posting engine.
 *
 * <ul>
 *   <li>Every operation runs at SERIALIZABLE isolation. Serialization failures surface as
 *       {@code ConcurrencyFailureException}s and are retried by {@link LedgerCommandService}.</li>
 *   <li>Account rows are locked with {@code SELECT ... FOR UPDATE} in ascending id order.</li>
 *   <li>Idempotency: a repeated key returns the originally recorded transaction.</li>
 *   <li>Balance convention: DEBIT decreases and CREDIT increases an account balance.</li>
 * </ul>
 */
@Service
public class LedgerTransferService {

    private static final int AMOUNT_SCALE = 4;
    private static final int DESCRIPTION_MAX = 500;

    private final LedgerAccountRepository accountRepository;
    private final LedgerTransactionRepository transactionRepository;
    private final BigDecimal feeRate;

    public LedgerTransferService(LedgerAccountRepository accountRepository,
                                 LedgerTransactionRepository transactionRepository,
                                 @Value("${ledger.fee.rate:0}") BigDecimal feeRate) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.feeRate = feeRate == null ? BigDecimal.ZERO : feeRate;
    }

    public record TransferCommand(String idempotencyKey, Long sourceAccountId, Long destinationAccountId,
                                  BigDecimal amount, String currency, String description) {
    }

    public record DepositCommand(String idempotencyKey, Long accountId, BigDecimal amount,
                                 String currency, String description) {
    }

    public record ReversalCommand(Long transactionId, String idempotencyKey, String reason) {
    }

    private record Leg(LedgerAccount account, EntrySide side, BigDecimal amount) {
    }

    // ------------------------------------------------------------------ transfer

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public TransactionResponse transfer(TransferCommand cmd) {
        String key = requireKey(cmd.idempotencyKey());
        Long sourceId = requireId(cmd.sourceAccountId(), "sourceAccountId");
        Long destinationId = requireId(cmd.destinationAccountId(), "destinationAccountId");
        if (sourceId.equals(destinationId)) {
            throw new InvalidTransferException("Source and destination accounts must be different");
        }
        BigDecimal amount = normalizeAmount(cmd.amount());

        Optional<LedgerTransaction> existing = transactionRepository.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return replayTransfer(existing.get(), sourceId, destinationId, amount);
        }

        BigDecimal fee = computeFee(amount);
        SortedSet<Long> accountIds = new TreeSet<>();
        accountIds.add(sourceId);
        accountIds.add(destinationId);
        Long feeAccountId = null;
        if (fee.signum() > 0) {
            LedgerAccount peek = accountRepository.findById(sourceId).orElseThrow(() -> notFound(sourceId));
            LedgerAccount feeAccount = accountRepository
                    .findFirstByAccountTypeAndCurrencyOrderByIdAsc(AccountType.REVENUE, peek.getCurrency())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "No fee account configured for currency " + peek.getCurrency()));
            feeAccountId = feeAccount.getId();
            accountIds.add(feeAccountId);
        }

        Map<Long, LedgerAccount> locked = lockAccounts(accountIds);
        LedgerAccount source = locked.get(sourceId);
        LedgerAccount destination = locked.get(destinationId);
        LedgerAccount feeAccount = feeAccountId == null ? null : locked.get(feeAccountId);

        List<LedgerAccount> involved = new ArrayList<>(List.of(source, destination));
        if (feeAccount != null) {
            involved.add(feeAccount);
        }
        involved.forEach(this::requireActive);
        String currency = requireSameCurrency(cmd.currency(), involved);

        BigDecimal totalDebit = amount.add(fee);
        if (source.getAccountType().isBalanceProtected() && source.getBalance().compareTo(totalDebit) < 0) {
            throw new InsufficientFundsException(source.getId(), source.getBalance(), totalDebit);
        }

        List<Leg> legs = new ArrayList<>();
        legs.add(new Leg(source, EntrySide.DEBIT, totalDebit));
        legs.add(new Leg(destination, EntrySide.CREDIT, amount));
        if (feeAccount != null) {
            legs.add(new Leg(feeAccount, EntrySide.CREDIT, fee));
        }

        LedgerTransaction tx = post(key, TransactionType.P2P_TRANSFER, currency, cmd.description(), null, legs);
        return TransactionResponse.from(tx, false);
    }

    // ------------------------------------------------------------------ deposit

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public TransactionResponse deposit(DepositCommand cmd) {
        String key = requireKey(cmd.idempotencyKey());
        Long accountId = requireId(cmd.accountId(), "accountId");
        BigDecimal amount = normalizeAmount(cmd.amount());

        Optional<LedgerTransaction> existing = transactionRepository.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            return replayDeposit(existing.get(), accountId, amount);
        }

        LedgerAccount destinationPeek = accountRepository.findById(accountId).orElseThrow(() -> notFound(accountId));
        String peekCurrency = destinationPeek.getCurrency();
        LedgerAccount settlementPeek = accountRepository
                .findFirstByAccountTypeAndCurrencyOrderByIdAsc(AccountType.SETTLEMENT, peekCurrency)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "No settlement account configured for currency " + peekCurrency));

        SortedSet<Long> ids = new TreeSet<>();
        ids.add(accountId);
        ids.add(settlementPeek.getId());
        Map<Long, LedgerAccount> locked = lockAccounts(ids);
        LedgerAccount destination = locked.get(accountId);
        LedgerAccount settlement = locked.get(settlementPeek.getId());

        if (destination.getAccountType() != AccountType.WALLET && destination.getAccountType() != AccountType.ASSET) {
            throw new InvalidTransferException("Deposits can only be credited to WALLET or ASSET accounts");
        }
        requireActive(destination);
        requireActive(settlement);
        String currency = requireSameCurrency(cmd.currency(), List.of(destination, settlement));

        List<Leg> legs = List.of(
                new Leg(settlement, EntrySide.DEBIT, amount),
                new Leg(destination, EntrySide.CREDIT, amount));
        LedgerTransaction tx = post(key, TransactionType.DEPOSIT, currency, cmd.description(), null, legs);
        return TransactionResponse.from(tx, false);
    }

    // ------------------------------------------------------------------ reversal

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public TransactionResponse reverse(ReversalCommand cmd) {
        Long originalId = requireId(cmd.transactionId(), "transactionId");
        String key = (cmd.idempotencyKey() == null || cmd.idempotencyKey().isBlank())
                ? "reversal-of-" + originalId
                : cmd.idempotencyKey().trim();

        Optional<LedgerTransaction> existing = transactionRepository.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            LedgerTransaction prior = existing.get();
            if (prior.getTransactionType() == TransactionType.REVERSAL
                    && originalId.equals(prior.getReversesTransactionId())) {
                return TransactionResponse.from(prior, true);
            }
            throw new DuplicateIdempotencyKeyException(
                    "Idempotency key '" + key + "' was already used for a different request");
        }

        LedgerTransaction original = transactionRepository.findById(originalId)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction not found: " + originalId));
        if (original.getTransactionType() == TransactionType.REVERSAL) {
            throw new InvalidTransferException("A reversal transaction cannot itself be reversed");
        }
        if (original.getStatus() != TransactionStatus.POSTED) {
            throw new InvalidTransferException("Transaction " + originalId + " cannot be reversed: status is "
                    + original.getStatus());
        }

        SortedSet<Long> ids = new TreeSet<>();
        for (LedgerEntry entry : original.getEntries()) {
            ids.add(entry.getAccount().getId());
        }
        Map<Long, LedgerAccount> locked = lockAccounts(ids);
        locked.values().forEach(this::requireActive);

        List<Leg> legs = new ArrayList<>();
        for (LedgerEntry entry : original.getEntries()) {
            legs.add(new Leg(locked.get(entry.getAccount().getId()), entry.getEntrySide().opposite(), entry.getAmount()));
        }

        String reason = (cmd.reason() == null || cmd.reason().isBlank()) ? "" : ": " + cmd.reason().trim();
        LedgerTransaction reversal = post(key, TransactionType.REVERSAL, original.getCurrency(),
                "Reversal of transaction " + originalId + reason, originalId, legs);

        original.markReversed();
        transactionRepository.save(original);
        return TransactionResponse.from(reversal, false);
    }

    // ------------------------------------------------------------------ posting core

    /**
     * Validates the double-entry invariants, applies the legs to the (already locked) accounts and persists the
     * transaction. Entries are created only AFTER the locks are held so that (created_at, id) ordering per account
     * matches the serial order of balance changes.
     */
    private LedgerTransaction post(String key, TransactionType type, String currency, String description,
                                   Long reversesTransactionId, List<Leg> legs) {
        if (legs.size() < 2) {
            throw new InvalidTransferException("A ledger transaction requires at least two legs");
        }

        BigDecimal debits = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        Map<LedgerAccount, BigDecimal> netByAccount = new IdentityHashMap<>();
        for (Leg leg : legs) {
            if (leg.amount().signum() <= 0) {
                throw new InvalidTransferException("Every ledger entry amount must be greater than 0.0000");
            }
            if (!currency.equals(leg.account().getCurrency())) {
                throw new CurrencyMismatchException("Account " + leg.account().getId() + " is denominated in "
                        + leg.account().getCurrency() + " but the transaction currency is " + currency);
            }
            BigDecimal signed = leg.side() == EntrySide.CREDIT ? leg.amount() : leg.amount().negate();
            netByAccount.merge(leg.account(), signed, BigDecimal::add);
            if (leg.side() == EntrySide.DEBIT) {
                debits = debits.add(leg.amount());
            } else {
                credits = credits.add(leg.amount());
            }
        }
        if (debits.compareTo(credits) != 0) {
            throw new InvalidTransferException("Unbalanced ledger transaction: debits=" + debits.toPlainString()
                    + " credits=" + credits.toPlainString());
        }

        for (Map.Entry<LedgerAccount, BigDecimal> net : netByAccount.entrySet()) {
            LedgerAccount account = net.getKey();
            BigDecimal after = account.getBalance().add(net.getValue());
            if (account.getAccountType().isBalanceProtected() && after.signum() < 0) {
                throw new InsufficientFundsException(account.getId(), account.getBalance(), net.getValue().negate());
            }
        }

        LedgerTransaction tx = new LedgerTransaction(key, type, currency, truncate(description), reversesTransactionId);
        for (Leg leg : legs) {
            BigDecimal balanceAfter = leg.account().apply(leg.side(), leg.amount());
            tx.addEntry(new LedgerEntry(tx, leg.account(), leg.side(), leg.amount(), balanceAfter));
        }
        for (LedgerAccount account : netByAccount.keySet()) {
            accountRepository.save(account);
        }
        return transactionRepository.saveAndFlush(tx);
    }

    /** Locks the accounts one by one in strictly ascending id order. */
    private Map<Long, LedgerAccount> lockAccounts(Collection<Long> ids) {
        List<Long> sorted = ids.stream().distinct().sorted().toList();
        Map<Long, LedgerAccount> locked = new LinkedHashMap<>();
        for (Long id : sorted) {
            LedgerAccount account = accountRepository.findByIdForUpdate(id).orElseThrow(() -> notFound(id));
            locked.put(id, account);
        }
        return locked;
    }

    // ------------------------------------------------------------------ replay checks

    private TransactionResponse replayTransfer(LedgerTransaction existing, Long sourceId, Long destinationId,
                                               BigDecimal amount) {
        boolean sameRequest = existing.getTransactionType() == TransactionType.P2P_TRANSFER
                && existing.getEntries().stream().anyMatch(e -> e.getEntrySide() == EntrySide.DEBIT
                        && sourceId.equals(e.getAccount().getId()))
                && existing.getEntries().stream().anyMatch(e -> e.getEntrySide() == EntrySide.CREDIT
                        && destinationId.equals(e.getAccount().getId())
                        && e.getAmount().compareTo(amount) == 0);
        if (!sameRequest) {
            throw new DuplicateIdempotencyKeyException("Idempotency key '" + existing.getIdempotencyKey()
                    + "' was already used for a different request");
        }
        return TransactionResponse.from(existing, true);
    }

    private TransactionResponse replayDeposit(LedgerTransaction existing, Long accountId, BigDecimal amount) {
        boolean sameRequest = existing.getTransactionType() == TransactionType.DEPOSIT
                && existing.getEntries().stream().anyMatch(e -> e.getEntrySide() == EntrySide.CREDIT
                        && accountId.equals(e.getAccount().getId())
                        && e.getAmount().compareTo(amount) == 0);
        if (!sameRequest) {
            throw new DuplicateIdempotencyKeyException("Idempotency key '" + existing.getIdempotencyKey()
                    + "' was already used for a different request");
        }
        return TransactionResponse.from(existing, true);
    }

    // ------------------------------------------------------------------ helpers

    private void requireActive(LedgerAccount account) {
        if (!account.isActive()) {
            throw new AccountNotActiveException("Account " + account.getId() + " (" + account.getAccountCode()
                    + ") is " + account.getStatus() + " and cannot take part in ledger transactions");
        }
    }

    private String requireSameCurrency(String requested, List<LedgerAccount> accounts) {
        String currency = accounts.get(0).getCurrency();
        for (LedgerAccount account : accounts) {
            if (!currency.equals(account.getCurrency())) {
                throw new CurrencyMismatchException("Currency mismatch between accounts: " + currency + " vs "
                        + account.getCurrency());
            }
        }
        if (requested != null && !requested.isBlank()
                && !requested.trim().toUpperCase(Locale.ROOT).equals(currency)) {
            throw new CurrencyMismatchException("Requested currency " + requested.trim().toUpperCase(Locale.ROOT)
                    + " does not match account currency " + currency);
        }
        return currency;
    }

    private BigDecimal computeFee(BigDecimal amount) {
        if (feeRate.signum() <= 0) {
            return BigDecimal.ZERO.setScale(AMOUNT_SCALE);
        }
        return amount.multiply(feeRate).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal normalizeAmount(BigDecimal amount) {
        if (amount == null) {
            throw new InvalidTransferException("amount is required");
        }
        if (amount.signum() <= 0) {
            throw new InvalidTransferException("amount must be greater than 0.0000");
        }
        if (amount.stripTrailingZeros().scale() > AMOUNT_SCALE) {
            throw new InvalidTransferException("amount supports at most " + AMOUNT_SCALE + " decimal places");
        }
        return amount.setScale(AMOUNT_SCALE, RoundingMode.UNNECESSARY);
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw new InvalidTransferException("An idempotency key is required");
        }
        return key.trim();
    }

    private static Long requireId(Long id, String name) {
        if (id == null) {
            throw new InvalidTransferException(name + " is required");
        }
        return id;
    }

    private static ResourceNotFoundException notFound(Long accountId) {
        return new ResourceNotFoundException("Ledger account not found: " + accountId);
    }

    private static String truncate(String description) {
        if (description == null) {
            return null;
        }
        return description.length() <= DESCRIPTION_MAX ? description : description.substring(0, DESCRIPTION_MAX);
    }
}
