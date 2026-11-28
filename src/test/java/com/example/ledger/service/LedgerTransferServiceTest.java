package com.example.ledger.service;

import com.example.ledger.domain.AccountStatus;
import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.EntrySide;
import com.example.ledger.domain.LedgerAccount;
import com.example.ledger.domain.LedgerEntry;
import com.example.ledger.domain.LedgerTransaction;
import com.example.ledger.domain.TransactionStatus;
import com.example.ledger.domain.TransactionType;
import com.example.ledger.dto.EntryResponse;
import com.example.ledger.dto.TransactionResponse;
import com.example.ledger.exception.AccountNotActiveException;
import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.exception.DuplicateIdempotencyKeyException;
import com.example.ledger.exception.InsufficientFundsException;
import com.example.ledger.exception.InvalidTransferException;
import com.example.ledger.repository.LedgerAccountRepository;
import com.example.ledger.repository.LedgerTransactionRepository;
import com.example.ledger.service.LedgerTransferService.DepositCommand;
import com.example.ledger.service.LedgerTransferService.ReversalCommand;
import com.example.ledger.service.LedgerTransferService.TransferCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LedgerTransferServiceTest {

    private static final String KEY = "key-00001";

    @Mock
    private LedgerAccountRepository accountRepository;
    @Mock
    private LedgerTransactionRepository transactionRepository;

    private LedgerTransferService service;
    private final AtomicLong transactionIds = new AtomicLong(200);

    @BeforeEach
    void setUp() {
        service = new LedgerTransferService(accountRepository, transactionRepository, BigDecimal.ZERO);
        lenient().when(transactionRepository.saveAndFlush(any(LedgerTransaction.class))).thenAnswer(invocation -> {
            LedgerTransaction tx = invocation.getArgument(0);
            ReflectionTestUtils.setField(tx, "id", transactionIds.incrementAndGet());
            long entryId = 1;
            for (LedgerEntry entry : tx.getEntries()) {
                ReflectionTestUtils.setField(entry, "id", entryId++);
            }
            return tx;
        });
    }

    // ------------------------------------------------------------------ helpers

    private static LedgerAccount account(long id, AccountType type, String currency, String balance) {
        LedgerAccount account = new LedgerAccount("ACC-" + id, null, type, currency);
        ReflectionTestUtils.setField(account, "id", id);
        ReflectionTestUtils.setField(account, "balance", new BigDecimal(balance));
        return account;
    }

    private void stubLock(LedgerAccount... accounts) {
        for (LedgerAccount account : accounts) {
            when(accountRepository.findByIdForUpdate(account.getId())).thenReturn(Optional.of(account));
        }
    }

    private static TransferCommand transfer(String key, long from, long to, String amount) {
        return new TransferCommand(key, from, to, new BigDecimal(amount), null, "test transfer");
    }

    private static BigDecimal sum(TransactionResponse response, EntrySide side) {
        return response.entries().stream()
                .filter(e -> e.entrySide() == side)
                .map(EntryResponse::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static LedgerTransaction postedTransfer(LedgerAccount source, LedgerAccount destination, String amount) {
        LedgerTransaction tx = new LedgerTransaction(KEY, TransactionType.P2P_TRANSFER, "USD", "original", null);
        ReflectionTestUtils.setField(tx, "id", 100L);
        BigDecimal value = new BigDecimal(amount);
        tx.addEntry(new LedgerEntry(tx, source, EntrySide.DEBIT, value, source.getBalance()));
        tx.addEntry(new LedgerEntry(tx, destination, EntrySide.CREDIT, value, destination.getBalance()));
        return tx;
    }

    // ------------------------------------------------------------------ transfer

    @Test
    void transferCreatesBalancedDebitAndCreditEntries() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "10.0000");
        stubLock(source, destination);

        TransactionResponse response = service.transfer(transfer(KEY, 5, 2, "25.50"));

        assertThat(response.status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(response.transactionType()).isEqualTo(TransactionType.P2P_TRANSFER);
        assertThat(response.currency()).isEqualTo("USD");
        assertThat(response.idempotentReplay()).isFalse();
        assertThat(response.entries()).hasSize(2);
        assertThat(sum(response, EntrySide.DEBIT)).isEqualByComparingTo("25.50");
        assertThat(sum(response, EntrySide.CREDIT)).isEqualByComparingTo(sum(response, EntrySide.DEBIT));

        assertThat(source.getBalance()).isEqualByComparingTo("74.50");
        assertThat(destination.getBalance()).isEqualByComparingTo("35.50");

        EntryResponse debit = response.entries().stream().filter(e -> e.entrySide() == EntrySide.DEBIT).findFirst().orElseThrow();
        EntryResponse credit = response.entries().stream().filter(e -> e.entrySide() == EntrySide.CREDIT).findFirst().orElseThrow();
        assertThat(debit.accountId()).isEqualTo(5L);
        assertThat(debit.runningBalanceAfter()).isEqualByComparingTo("74.50");
        assertThat(credit.accountId()).isEqualTo(2L);
        assertThat(credit.runningBalanceAfter()).isEqualByComparingTo("35.50");
        verify(transactionRepository).saveAndFlush(any(LedgerTransaction.class));
    }

    @Test
    void locksAccountsInAscendingIdOrderForBidirectionalTransfers() {
        LedgerAccount low = account(2, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount high = account(5, AccountType.WALLET, "USD", "100.0000");
        stubLock(low, high);

        service.transfer(transfer("key-A-0001", 5, 2, "10.00"));
        service.transfer(transfer("key-B-0002", 2, 5, "10.00"));

        ArgumentCaptor<Long> captor = ArgumentCaptor.forClass(Long.class);
        verify(accountRepository, times(4)).findByIdForUpdate(captor.capture());
        assertThat(captor.getAllValues()).containsExactly(2L, 5L, 2L, 5L);
    }

    @Test
    void duplicateIdempotencyKeyReturnsExistingTransactionWithoutMutatingBalances() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "74.5000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "35.5000");
        LedgerTransaction existing = postedTransfer(source, destination, "25.50");
        when(transactionRepository.findByIdempotencyKey(KEY)).thenReturn(Optional.of(existing));

        TransactionResponse response = service.transfer(transfer(KEY, 5, 2, "25.50"));

        assertThat(response.idempotentReplay()).isTrue();
        assertThat(response.id()).isEqualTo(100L);
        assertThat(source.getBalance()).isEqualByComparingTo("74.50");
        assertThat(destination.getBalance()).isEqualByComparingTo("35.50");
        verify(accountRepository, never()).findByIdForUpdate(any());
        verify(transactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void idempotencyKeyReusedWithDifferentPayloadIsRejected() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "74.5000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "35.5000");
        when(transactionRepository.findByIdempotencyKey(KEY))
                .thenReturn(Optional.of(postedTransfer(source, destination, "25.50")));

        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "99.00")))
                .isInstanceOf(DuplicateIdempotencyKeyException.class);
        verify(transactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void insufficientFundsAreRejectedAndNothingIsPersisted() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "10.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "0.0000");
        stubLock(source, destination);

        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "25.50")))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(source.getBalance()).isEqualByComparingTo("10.00");
        assertThat(destination.getBalance()).isEqualByComparingTo("0.00");
        verify(transactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void frozenSourceAccountIsRejected() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        source.setStatus(AccountStatus.FROZEN);
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "0.0000");
        stubLock(source, destination);

        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "5.00")))
                .isInstanceOf(AccountNotActiveException.class);
        verify(transactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void closedDestinationAccountIsRejected() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "0.0000");
        destination.setStatus(AccountStatus.CLOSED);
        stubLock(source, destination);

        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "5.00")))
                .isInstanceOf(AccountNotActiveException.class);
        assertThat(source.getBalance()).isEqualByComparingTo("100.00");
    }

    @Test
    void currencyMismatchBetweenAccountsIsRejected() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "INR", "0.0000");
        stubLock(source, destination);

        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "5.00")))
                .isInstanceOf(CurrencyMismatchException.class);
        verify(transactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void requestedCurrencyThatDiffersFromAccountCurrencyIsRejected() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "0.0000");
        stubLock(source, destination);

        TransferCommand command = new TransferCommand(KEY, 5L, 2L, new BigDecimal("5.00"), "EUR", null);
        assertThatThrownBy(() -> service.transfer(command)).isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void selfTransferIsRejectedBeforeTouchingTheDatabase() {
        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 5, "5.00")))
                .isInstanceOf(InvalidTransferException.class);
        verifyNoInteractions(accountRepository, transactionRepository);
    }

    @Test
    void nonPositiveAndOverPreciseAmountsAreRejected() {
        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "0")))
                .isInstanceOf(InvalidTransferException.class);
        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "-1.00")))
                .isInstanceOf(InvalidTransferException.class);
        assertThatThrownBy(() -> service.transfer(transfer(KEY, 5, 2, "1.00001")))
                .isInstanceOf(InvalidTransferException.class);
        verifyNoInteractions(accountRepository);
    }

    @Test
    void missingIdempotencyKeyIsRejected() {
        assertThatThrownBy(() -> service.transfer(transfer(" ", 5, 2, "5.00")))
                .isInstanceOf(InvalidTransferException.class);
    }

    @Test
    void feeLegKeepsTheTransactionBalanced() {
        LedgerTransferService feeService =
                new LedgerTransferService(accountRepository, transactionRepository, new BigDecimal("0.01"));
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "200.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "0.0000");
        LedgerAccount fee = account(9, AccountType.REVENUE, "USD", "0.0000");
        when(accountRepository.findById(5L)).thenReturn(Optional.of(source));
        when(accountRepository.findFirstByAccountTypeAndCurrencyOrderByIdAsc(AccountType.REVENUE, "USD"))
                .thenReturn(Optional.of(fee));
        stubLock(source, destination, fee);

        TransactionResponse response = feeService.transfer(transfer(KEY, 5, 2, "100.00"));

        assertThat(response.entries()).hasSize(3);
        assertThat(sum(response, EntrySide.DEBIT)).isEqualByComparingTo("101.00");
        assertThat(sum(response, EntrySide.CREDIT)).isEqualByComparingTo("101.00");
        assertThat(source.getBalance()).isEqualByComparingTo("99.00");
        assertThat(destination.getBalance()).isEqualByComparingTo("100.00");
        assertThat(fee.getBalance()).isEqualByComparingTo("1.00");

        ArgumentCaptor<Long> captor = ArgumentCaptor.forClass(Long.class);
        verify(accountRepository, times(3)).findByIdForUpdate(captor.capture());
        assertThat(captor.getAllValues()).containsExactly(2L, 5L, 9L);
    }

    // ------------------------------------------------------------------ deposit

    @Test
    void depositDebitsSettlementAccountAndCreditsWallet() {
        LedgerAccount settlement = account(1, AccountType.SETTLEMENT, "USD", "0.0000");
        LedgerAccount wallet = account(7, AccountType.WALLET, "USD", "0.0000");
        when(accountRepository.findById(7L)).thenReturn(Optional.of(wallet));
        when(accountRepository.findFirstByAccountTypeAndCurrencyOrderByIdAsc(AccountType.SETTLEMENT, "USD"))
                .thenReturn(Optional.of(settlement));
        stubLock(settlement, wallet);

        TransactionResponse response = service.deposit(
                new DepositCommand("dep-00001", 7L, new BigDecimal("100.00"), "USD", "top up"));

        assertThat(response.transactionType()).isEqualTo(TransactionType.DEPOSIT);
        assertThat(sum(response, EntrySide.DEBIT)).isEqualByComparingTo(sum(response, EntrySide.CREDIT));
        assertThat(wallet.getBalance()).isEqualByComparingTo("100.00");
        assertThat(settlement.getBalance()).isEqualByComparingTo("-100.00");
    }

    @Test
    void depositIntoNonWalletAccountIsRejected() {
        LedgerAccount settlement = account(1, AccountType.SETTLEMENT, "USD", "0.0000");
        LedgerAccount revenue = account(3, AccountType.REVENUE, "USD", "0.0000");
        when(accountRepository.findById(3L)).thenReturn(Optional.of(revenue));
        when(accountRepository.findFirstByAccountTypeAndCurrencyOrderByIdAsc(AccountType.SETTLEMENT, "USD"))
                .thenReturn(Optional.of(settlement));
        stubLock(settlement, revenue);

        assertThatThrownBy(() -> service.deposit(
                new DepositCommand("dep-00002", 3L, new BigDecimal("1.00"), null, null)))
                .isInstanceOf(InvalidTransferException.class);
    }

    // ------------------------------------------------------------------ reversal

    @Test
    void reversalPostsMirroredEntriesAndMarksOriginalReversed() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "74.5000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "35.5000");
        LedgerTransaction original = postedTransfer(source, destination, "25.50");
        when(transactionRepository.findById(100L)).thenReturn(Optional.of(original));
        stubLock(source, destination);

        TransactionResponse response = service.reverse(new ReversalCommand(100L, null, "customer request"));

        assertThat(response.transactionType()).isEqualTo(TransactionType.REVERSAL);
        assertThat(response.reversesTransactionId()).isEqualTo(100L);
        assertThat(response.idempotencyKey()).isEqualTo("reversal-of-100");
        assertThat(sum(response, EntrySide.DEBIT)).isEqualByComparingTo(sum(response, EntrySide.CREDIT));
        assertThat(original.getStatus()).isEqualTo(TransactionStatus.REVERSED);
        assertThat(source.getBalance()).isEqualByComparingTo("100.00");
        assertThat(destination.getBalance()).isEqualByComparingTo("10.00");
        verify(transactionRepository).save(original);

        EntryResponse onSource = response.entries().stream().filter(e -> e.accountId() == 5L).findFirst().orElseThrow();
        assertThat(onSource.entrySide()).isEqualTo(EntrySide.CREDIT);
    }

    @Test
    void reversingTheSameKeyTwiceReturnsTheRecordedReversal() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "10.0000");
        LedgerTransaction reversal = new LedgerTransaction("reversal-of-100", TransactionType.REVERSAL, "USD", "r", 100L);
        ReflectionTestUtils.setField(reversal, "id", 150L);
        reversal.addEntry(new LedgerEntry(reversal, destination, EntrySide.DEBIT, new BigDecimal("25.50"), destination.getBalance()));
        reversal.addEntry(new LedgerEntry(reversal, source, EntrySide.CREDIT, new BigDecimal("25.50"), source.getBalance()));
        when(transactionRepository.findByIdempotencyKey("reversal-of-100")).thenReturn(Optional.of(reversal));

        TransactionResponse response = service.reverse(new ReversalCommand(100L, null, null));

        assertThat(response.idempotentReplay()).isTrue();
        assertThat(response.id()).isEqualTo(150L);
        verify(accountRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void alreadyReversedTransactionCannotBeReversedAgain() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "10.0000");
        LedgerTransaction original = postedTransfer(source, destination, "25.50");
        original.markReversed();
        when(transactionRepository.findById(100L)).thenReturn(Optional.of(original));

        assertThatThrownBy(() -> service.reverse(new ReversalCommand(100L, "other-key-1", null)))
                .isInstanceOf(InvalidTransferException.class);
        verify(transactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void reversalIsRejectedWhenTheCounterpartyNoLongerHasTheFunds() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "74.5000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "5.0000");
        LedgerTransaction original = postedTransfer(source, destination, "25.50");
        when(transactionRepository.findById(100L)).thenReturn(Optional.of(original));
        stubLock(source, destination);

        assertThatThrownBy(() -> service.reverse(new ReversalCommand(100L, null, null)))
                .isInstanceOf(InsufficientFundsException.class);
        assertThat(original.getStatus()).isEqualTo(TransactionStatus.POSTED);
    }

    @Test
    void reversalOfUnknownTransactionIsNotFound() {
        when(transactionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.reverse(new ReversalCommand(999L, null, null)))
                .isInstanceOf(com.example.ledger.exception.ResourceNotFoundException.class);
    }

    @Test
    void aReversalCannotBeReversed() {
        LedgerAccount source = account(5, AccountType.WALLET, "USD", "100.0000");
        LedgerAccount destination = account(2, AccountType.WALLET, "USD", "10.0000");
        LedgerTransaction reversal = new LedgerTransaction("reversal-of-1", TransactionType.REVERSAL, "USD", "r", 1L);
        ReflectionTestUtils.setField(reversal, "id", 300L);
        reversal.addEntry(new LedgerEntry(reversal, destination, EntrySide.DEBIT, BigDecimal.ONE, destination.getBalance()));
        reversal.addEntry(new LedgerEntry(reversal, source, EntrySide.CREDIT, BigDecimal.ONE, source.getBalance()));
        when(transactionRepository.findById(300L)).thenReturn(Optional.of(reversal));

        assertThatThrownBy(() -> service.reverse(new ReversalCommand(300L, null, null)))
                .isInstanceOf(InvalidTransferException.class);
    }
}
