package com.example.ledger.reconciliation;

import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.EntrySide;
import com.example.ledger.domain.LedgerAccount;
import com.example.ledger.domain.LedgerEntry;
import com.example.ledger.domain.LedgerTransaction;
import com.example.ledger.domain.TransactionType;
import com.example.ledger.reconciliation.ReconciliationReports.Anomaly;
import com.example.ledger.reconciliation.ReconciliationReports.AnomalyReport;
import com.example.ledger.reconciliation.ReconciliationReports.AnomalyType;
import com.example.ledger.reconciliation.ReconciliationReports.BalanceIntegrityReport;
import com.example.ledger.reconciliation.ReconciliationReports.DailySummaryRow;
import com.example.ledger.reconciliation.ReconciliationReports.ReconciliationSummary;
import com.example.ledger.reconciliation.ReconciliationReports.TrialBalanceReport;
import com.example.ledger.repository.AccountSideTotal;
import com.example.ledger.repository.LedgerAccountRepository;
import com.example.ledger.repository.LedgerEntryRepository;
import com.example.ledger.repository.LedgerTransactionRepository;
import com.example.ledger.repository.TransactionSideTotal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReconciliationServiceTest {

    private static final Instant BASE = Instant.parse("2026-01-01T10:00:00Z");

    @Mock
    private LedgerEntryRepository entryRepository;
    @Mock
    private LedgerAccountRepository accountRepository;
    @Mock
    private LedgerTransactionRepository transactionRepository;

    private ReconciliationService service;
    private long nextEntryId = 1;

    @BeforeEach
    void setUp() {
        service = new ReconciliationService(entryRepository, accountRepository, transactionRepository,
                new ReconciliationProperties(3.0, 5, 20, 60, 5));
    }

    // ------------------------------------------------------------------ helpers

    private static LedgerAccount account(long id, AccountType type, String currency, String balance) {
        LedgerAccount account = new LedgerAccount("ACC-" + id, null, type, currency);
        ReflectionTestUtils.setField(account, "id", id);
        ReflectionTestUtils.setField(account, "balance", new BigDecimal(balance));
        return account;
    }

    private LedgerEntry entry(LedgerAccount account, EntrySide side, String amount, String balanceAfter, Instant at) {
        long id = nextEntryId++;
        LedgerTransaction tx = new LedgerTransaction("k-" + id, TransactionType.P2P_TRANSFER, account.getCurrency(), null, null);
        ReflectionTestUtils.setField(tx, "id", id);
        LedgerEntry entry = new LedgerEntry(tx, account, side, new BigDecimal(amount), new BigDecimal(balanceAfter));
        ReflectionTestUtils.setField(entry, "id", id);
        ReflectionTestUtils.setField(entry, "createdAt", at);
        return entry;
    }

    private static List<Anomaly> ofType(AnomalyReport report, AnomalyType type) {
        return report.anomalies().stream().filter(a -> a.type() == type).toList();
    }

    // ------------------------------------------------------------------ trial balance

    @Test
    void trialBalanceIsBalancedWhenEveryTransactionHasEqualDebitsAndCredits() {
        when(entryRepository.totalsByTransactionAndSide(any())).thenReturn(List.of(
                new TransactionSideTotal(1L, "USD", EntrySide.DEBIT, new BigDecimal("100.0000")),
                new TransactionSideTotal(1L, "USD", EntrySide.CREDIT, new BigDecimal("100.0000")),
                new TransactionSideTotal(2L, "INR", EntrySide.DEBIT, new BigDecimal("50.0000")),
                new TransactionSideTotal(2L, "INR", EntrySide.CREDIT, new BigDecimal("50.0000"))));

        TrialBalanceReport report = service.trialBalance();

        assertThat(report.balanced()).isTrue();
        assertThat(report.transactionsChecked()).isEqualTo(2);
        assertThat(report.unbalancedTransactions()).isEmpty();
        assertThat(report.currencyTotals()).hasSize(2);
        assertThat(report.currencyTotals()).allSatisfy(t -> assertThat(t.difference()).isEqualByComparingTo("0"));
    }

    @Test
    void trialBalanceFlagsUnbalancedTransactions() {
        when(entryRepository.totalsByTransactionAndSide(any())).thenReturn(List.of(
                new TransactionSideTotal(1L, "USD", EntrySide.DEBIT, new BigDecimal("100.0000")),
                new TransactionSideTotal(1L, "USD", EntrySide.CREDIT, new BigDecimal("100.0000")),
                new TransactionSideTotal(3L, "USD", EntrySide.DEBIT, new BigDecimal("100.0000")),
                new TransactionSideTotal(3L, "USD", EntrySide.CREDIT, new BigDecimal("90.0000")),
                new TransactionSideTotal(4L, "USD", EntrySide.DEBIT, new BigDecimal("5.0000"))));

        TrialBalanceReport report = service.trialBalance();

        assertThat(report.balanced()).isFalse();
        assertThat(report.unbalancedTransactions()).hasSize(2);
        assertThat(report.unbalancedTransactions().get(0).transactionId()).isEqualTo(3L);
        assertThat(report.unbalancedTransactions().get(0).difference()).isEqualByComparingTo("10");
        assertThat(report.unbalancedTransactions().get(1).transactionId()).isEqualTo(4L);
        assertThat(report.currencyTotals()).singleElement().satisfies(t -> {
            assertThat(t.currency()).isEqualTo("USD");
            assertThat(t.totalDebits()).isEqualByComparingTo("205");
            assertThat(t.totalCredits()).isEqualByComparingTo("190");
            assertThat(t.balanced()).isFalse();
        });
    }

    @Test
    void trialBalanceOfAnEmptyLedgerIsBalanced() {
        when(entryRepository.totalsByTransactionAndSide(any())).thenReturn(List.of());

        TrialBalanceReport report = service.trialBalance();

        assertThat(report.balanced()).isTrue();
        assertThat(report.transactionsChecked()).isZero();
    }

    // ------------------------------------------------------------------ balance integrity

    @Test
    void balanceIntegrityDetectsDriftBetweenRecordedAndDerivedBalances() {
        LedgerAccount ok = account(1, AccountType.WALLET, "USD", "75.0000");
        LedgerAccount drifted = account(2, AccountType.WALLET, "USD", "40.0000");
        LedgerAccount noEntries = account(3, AccountType.WALLET, "USD", "5.0000");
        LedgerAccount untouched = account(4, AccountType.WALLET, "USD", "0.0000");
        when(accountRepository.findAllByOrderByIdAsc()).thenReturn(List.of(ok, drifted, noEntries, untouched));
        when(entryRepository.totalsByAccountAndSide()).thenReturn(List.of(
                new AccountSideTotal(1L, EntrySide.CREDIT, new BigDecimal("100.0000")),
                new AccountSideTotal(1L, EntrySide.DEBIT, new BigDecimal("25.0000")),
                new AccountSideTotal(2L, EntrySide.CREDIT, new BigDecimal("25.0000"))));

        BalanceIntegrityReport report = service.balanceIntegrity();

        assertThat(report.consistent()).isFalse();
        assertThat(report.accountsChecked()).isEqualTo(4);
        assertThat(report.drifts()).hasSize(2);
        assertThat(report.drifts().get(0).accountId()).isEqualTo(2L);
        assertThat(report.drifts().get(0).drift()).isEqualByComparingTo("15");
        assertThat(report.drifts().get(1).accountId()).isEqualTo(3L);
        assertThat(report.drifts().get(1).derivedBalance()).isEqualByComparingTo("0");
    }

    @Test
    void balanceIntegrityIsConsistentWhenEverythingMatches() {
        LedgerAccount settlement = account(1, AccountType.SETTLEMENT, "USD", "-100.0000");
        LedgerAccount wallet = account(2, AccountType.WALLET, "USD", "100.0000");
        when(accountRepository.findAllByOrderByIdAsc()).thenReturn(List.of(settlement, wallet));
        when(entryRepository.totalsByAccountAndSide()).thenReturn(List.of(
                new AccountSideTotal(1L, EntrySide.DEBIT, new BigDecimal("100.0000")),
                new AccountSideTotal(2L, EntrySide.CREDIT, new BigDecimal("100.0000"))));

        assertThat(service.balanceIntegrity().consistent()).isTrue();
    }

    // ------------------------------------------------------------------ anomalies

    @Test
    void flagsNegativeWalletBalance() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "-30.0000");
        List<LedgerEntry> entries = List.of(
                entry(wallet, EntrySide.CREDIT, "50.0000", "50.0000", BASE),
                entry(wallet, EntrySide.DEBIT, "80.0000", "-30.0000", BASE.plus(1, ChronoUnit.HOURS)));
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>(entries));

        AnomalyReport report = service.anomalies();

        assertThat(ofType(report, AnomalyType.NEGATIVE_BALANCE)).hasSize(1);
        assertThat(ofType(report, AnomalyType.NEGATIVE_BALANCE).get(0).entryId()).isEqualTo(entries.get(1).getId());
        assertThat(ofType(report, AnomalyType.RUNNING_BALANCE_MISMATCH)).isEmpty();
        assertThat(ofType(report, AnomalyType.BALANCE_MISMATCH)).isEmpty();
    }

    @Test
    void settlementAccountsMayLegitimatelyGoNegative() {
        LedgerAccount settlement = account(1, AccountType.SETTLEMENT, "USD", "-80.0000");
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>(List.of(
                entry(settlement, EntrySide.DEBIT, "80.0000", "-80.0000", BASE))));

        assertThat(service.anomalies().anomalyCount()).isZero();
    }

    @Test
    void flagsRunningBalanceThatDivergesFromEntryHistory() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "100.0000");
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>(List.of(
                entry(wallet, EntrySide.CREDIT, "100.0000", "90.0000", BASE))));

        AnomalyReport report = service.anomalies();

        assertThat(ofType(report, AnomalyType.RUNNING_BALANCE_MISMATCH)).hasSize(1);
        assertThat(report.countsByType().get(AnomalyType.RUNNING_BALANCE_MISMATCH)).isEqualTo(1L);
    }

    @Test
    void flagsCurrentBalanceThatDiffersFromDerivedBalance() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "10.0000");
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>(List.of(
                entry(wallet, EntrySide.CREDIT, "100.0000", "100.0000", BASE))));

        AnomalyReport report = service.anomalies();

        assertThat(ofType(report, AnomalyType.BALANCE_MISMATCH)).hasSize(1);
    }

    @Test
    void flagsOutlierAmountRelativeToRollingBaseline() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "1060.0000");
        List<LedgerEntry> entries = new ArrayList<>();
        BigDecimal running = BigDecimal.ZERO;
        double[] amounts = {10, 11, 9, 10, 12, 10};
        for (int i = 0; i < amounts.length; i++) {
            running = running.add(BigDecimal.valueOf(amounts[i]));
            entries.add(entry(wallet, EntrySide.CREDIT, String.valueOf(amounts[i]), running.toPlainString(),
                    BASE.plus(i * 10L, ChronoUnit.MINUTES)));
        }
        running = running.add(new BigDecimal("1000"));
        entries.add(entry(wallet, EntrySide.CREDIT, "1000", running.toPlainString(), BASE.plus(2, ChronoUnit.HOURS)));
        ReflectionTestUtils.setField(wallet, "balance", running);
        when(entryRepository.findAllForAnalysis(any())).thenReturn(entries);

        AnomalyReport report = service.anomalies();

        List<Anomaly> outliers = ofType(report, AnomalyType.LARGE_TRANSACTION);
        assertThat(outliers).hasSize(1);
        assertThat(outliers.get(0).amount()).isEqualByComparingTo("1000");
        assertThat(outliers.get(0).score()).isGreaterThanOrEqualTo(3.0);
        assertThat(ofType(report, AnomalyType.BURST_ACTIVITY)).isEmpty();
    }

    @Test
    void doesNotFlagOutliersBeforeEnoughHistoryExists() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "1010.0000");
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>(List.of(
                entry(wallet, EntrySide.CREDIT, "10", "10", BASE),
                entry(wallet, EntrySide.CREDIT, "1000", "1010", BASE.plus(1, ChronoUnit.HOURS)))));

        assertThat(ofType(service.anomalies(), AnomalyType.LARGE_TRANSACTION)).isEmpty();
    }

    @Test
    void flagsBurstOfRapidFireEntriesExactlyOnce() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "70.0000");
        List<LedgerEntry> entries = new ArrayList<>();
        BigDecimal running = BigDecimal.ZERO;
        for (int i = 0; i < 7; i++) {
            running = running.add(BigDecimal.TEN);
            entries.add(entry(wallet, EntrySide.CREDIT, "10", running.toPlainString(), BASE.plusSeconds(i)));
        }
        when(entryRepository.findAllForAnalysis(any())).thenReturn(entries);

        AnomalyReport report = service.anomalies();

        List<Anomaly> bursts = ofType(report, AnomalyType.BURST_ACTIVITY);
        assertThat(bursts).hasSize(1);
        assertThat(bursts.get(0).score()).isEqualTo(5.0);
        assertThat(ofType(report, AnomalyType.LARGE_TRANSACTION)).isEmpty();
    }

    @Test
    void entriesSpreadOverTimeAreNotABurst() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "70.0000");
        List<LedgerEntry> entries = new ArrayList<>();
        BigDecimal running = BigDecimal.ZERO;
        for (int i = 0; i < 7; i++) {
            running = running.add(BigDecimal.TEN);
            entries.add(entry(wallet, EntrySide.CREDIT, "10", running.toPlainString(), BASE.plus(i * 5L, ChronoUnit.MINUTES)));
        }
        when(entryRepository.findAllForAnalysis(any())).thenReturn(entries);

        assertThat(service.anomalies().anomalyCount()).isZero();
    }

    // ------------------------------------------------------------------ summary & daily rollup

    @Test
    void summaryIsHealthyOnlyWhenAllChecksPass() {
        when(entryRepository.totalsByTransactionAndSide(any())).thenReturn(List.of(
                new TransactionSideTotal(1L, "USD", EntrySide.DEBIT, new BigDecimal("10")),
                new TransactionSideTotal(1L, "USD", EntrySide.CREDIT, new BigDecimal("10"))));
        when(accountRepository.findAllByOrderByIdAsc()).thenReturn(List.of());
        when(entryRepository.totalsByAccountAndSide()).thenReturn(List.of());
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>());
        when(transactionRepository.count()).thenReturn(1L);

        ReconciliationSummary summary = service.summary();

        assertThat(summary.healthy()).isTrue();
        assertThat(summary.ledgerBalanced()).isTrue();
        assertThat(summary.transactionCount()).isEqualTo(1L);
        assertThat(summary.anomalyCount()).isZero();
    }

    @Test
    void summaryIsUnhealthyWhenLedgerIsUnbalanced() {
        when(entryRepository.totalsByTransactionAndSide(any())).thenReturn(List.of(
                new TransactionSideTotal(1L, "USD", EntrySide.DEBIT, new BigDecimal("10"))));
        when(accountRepository.findAllByOrderByIdAsc()).thenReturn(List.of());
        when(entryRepository.totalsByAccountAndSide()).thenReturn(List.of());
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>());
        when(transactionRepository.count()).thenReturn(1L);

        ReconciliationSummary summary = service.summary();

        assertThat(summary.healthy()).isFalse();
        assertThat(summary.unbalancedTransactions()).isEqualTo(1);
    }

    @Test
    void dailySummaryAggregatesByDayCurrencyAndAccountType() {
        LedgerAccount wallet = account(1, AccountType.WALLET, "USD", "0");
        LedgerAccount settlement = account(2, AccountType.SETTLEMENT, "USD", "0");
        Instant now = Instant.now().minus(1, ChronoUnit.HOURS);
        when(entryRepository.findAllForAnalysis(any())).thenReturn(new ArrayList<>(List.of(
                entry(wallet, EntrySide.CREDIT, "100", "100", now),
                entry(wallet, EntrySide.DEBIT, "30", "70", now),
                entry(settlement, EntrySide.DEBIT, "100", "-100", now),
                entry(wallet, EntrySide.CREDIT, "5", "5", Instant.now().minus(400, ChronoUnit.DAYS)))));

        List<DailySummaryRow> rows = service.dailySummary(30);

        assertThat(rows).hasSize(2);
        DailySummaryRow walletRow = rows.stream().filter(r -> r.accountType() == AccountType.WALLET).findFirst().orElseThrow();
        assertThat(walletRow.entryCount()).isEqualTo(2);
        assertThat(walletRow.creditTotal()).isEqualByComparingTo("100");
        assertThat(walletRow.debitTotal()).isEqualByComparingTo("30");
        assertThat(walletRow.netFlow()).isEqualByComparingTo("70");
        DailySummaryRow settlementRow = rows.stream().filter(r -> r.accountType() == AccountType.SETTLEMENT).findFirst().orElseThrow();
        assertThat(settlementRow.netFlow()).isEqualByComparingTo("-100");
    }
}
