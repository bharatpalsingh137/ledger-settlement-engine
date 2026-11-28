package com.example.ledger.reconciliation;

import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.EntrySide;
import com.example.ledger.domain.LedgerAccount;
import com.example.ledger.domain.LedgerEntry;
import com.example.ledger.domain.TransactionStatus;
import com.example.ledger.reconciliation.ReconciliationReports.Anomaly;
import com.example.ledger.reconciliation.ReconciliationReports.AnomalyReport;
import com.example.ledger.reconciliation.ReconciliationReports.AnomalyType;
import com.example.ledger.reconciliation.ReconciliationReports.BalanceDrift;
import com.example.ledger.reconciliation.ReconciliationReports.BalanceIntegrityReport;
import com.example.ledger.reconciliation.ReconciliationReports.CurrencyTotals;
import com.example.ledger.reconciliation.ReconciliationReports.DailySummaryRow;
import com.example.ledger.reconciliation.ReconciliationReports.ReconciliationSummary;
import com.example.ledger.reconciliation.ReconciliationReports.TrialBalanceReport;
import com.example.ledger.reconciliation.ReconciliationReports.UnbalancedTransaction;
import com.example.ledger.repository.AccountSideTotal;
import com.example.ledger.repository.LedgerAccountRepository;
import com.example.ledger.repository.LedgerEntryRepository;
import com.example.ledger.repository.LedgerTransactionRepository;
import com.example.ledger.repository.TransactionSideTotal;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Java counterpart of {@code sql/reconciliation_queries.sql}. It uses portable JPQL aggregates so it runs on
 * PostgreSQL and H2 alike; for very large ledgers prefer running the SQL script directly on a read replica.
 */
@Service
@Transactional(readOnly = true)
public class ReconciliationService {

    private static final List<TransactionStatus> POSTED = List.of(TransactionStatus.POSTED, TransactionStatus.REVERSED);
    private static final double MAX_SCORE = 999.0;

    private final LedgerEntryRepository entryRepository;
    private final LedgerAccountRepository accountRepository;
    private final LedgerTransactionRepository transactionRepository;
    private final ReconciliationProperties properties;

    public ReconciliationService(LedgerEntryRepository entryRepository,
                                 LedgerAccountRepository accountRepository,
                                 LedgerTransactionRepository transactionRepository,
                                 ReconciliationProperties properties) {
        this.entryRepository = entryRepository;
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.properties = properties;
    }

    // ------------------------------------------------------------------ summary

    public ReconciliationSummary summary() {
        TrialBalanceReport trialBalance = trialBalance();
        BalanceIntegrityReport integrity = balanceIntegrity();
        AnomalyReport anomalies = anomalies();
        boolean healthy = trialBalance.balanced() && integrity.consistent() && anomalies.anomalyCount() == 0;
        return new ReconciliationSummary(Instant.now(), healthy, transactionRepository.count(),
                trialBalance.balanced(), trialBalance.unbalancedTransactions().size(), integrity.drifts().size(),
                anomalies.anomalyCount(), anomalies.countsByType(), trialBalance.currencyTotals());
    }

    // ------------------------------------------------------------------ trial balance

    public TrialBalanceReport trialBalance() {
        List<TransactionSideTotal> rows = entryRepository.totalsByTransactionAndSide(POSTED);

        Map<Long, SideTotals> perTransaction = new LinkedHashMap<>();
        for (TransactionSideTotal row : rows) {
            SideTotals totals = perTransaction.computeIfAbsent(row.transactionId(), id -> new SideTotals(row.currency()));
            totals.add(row.entrySide(), row.total());
        }

        List<UnbalancedTransaction> unbalanced = new ArrayList<>();
        Map<String, SideTotals> perCurrency = new TreeMap<>();
        for (Map.Entry<Long, SideTotals> e : perTransaction.entrySet()) {
            SideTotals t = e.getValue();
            perCurrency.computeIfAbsent(t.currency, c -> new SideTotals(c)).addAll(t.debits, t.credits);
            if (t.debits.compareTo(t.credits) != 0) {
                unbalanced.add(new UnbalancedTransaction(e.getKey(), t.currency, t.debits, t.credits,
                        t.debits.subtract(t.credits)));
            }
        }

        List<CurrencyTotals> currencyTotals = perCurrency.values().stream()
                .map(t -> new CurrencyTotals(t.currency, t.debits, t.credits, t.debits.subtract(t.credits),
                        t.debits.compareTo(t.credits) == 0))
                .toList();
        boolean balanced = unbalanced.isEmpty() && currencyTotals.stream().allMatch(CurrencyTotals::balanced);
        return new TrialBalanceReport(Instant.now(), balanced, perTransaction.size(), currencyTotals, unbalanced);
    }

    // ------------------------------------------------------------------ balance integrity

    public BalanceIntegrityReport balanceIntegrity() {
        List<LedgerAccount> accounts = accountRepository.findAllByOrderByIdAsc();
        Map<Long, BigDecimal> derived = new HashMap<>();
        for (AccountSideTotal row : entryRepository.totalsByAccountAndSide()) {
            BigDecimal signed = row.entrySide() == EntrySide.CREDIT ? row.total() : row.total().negate();
            derived.merge(row.accountId(), signed, BigDecimal::add);
        }

        List<BalanceDrift> drifts = new ArrayList<>();
        for (LedgerAccount account : accounts) {
            BigDecimal derivedBalance = derived.getOrDefault(account.getId(), BigDecimal.ZERO);
            if (account.getBalance().compareTo(derivedBalance) != 0) {
                drifts.add(new BalanceDrift(account.getId(), account.getAccountCode(), account.getCurrency(),
                        account.getBalance(), derivedBalance, account.getBalance().subtract(derivedBalance)));
            }
        }
        return new BalanceIntegrityReport(Instant.now(), drifts.isEmpty(), accounts.size(), drifts);
    }

    // ------------------------------------------------------------------ anomalies

    public AnomalyReport anomalies() {
        List<LedgerEntry> entries = entryRepository.findAllForAnalysis(POSTED);

        Map<Long, List<LedgerEntry>> byAccount = new LinkedHashMap<>();
        for (LedgerEntry entry : entries) {
            byAccount.computeIfAbsent(entry.getAccount().getId(), id -> new ArrayList<>()).add(entry);
        }

        List<Anomaly> anomalies = new ArrayList<>();
        for (List<LedgerEntry> accountEntries : byAccount.values()) {
            accountEntries.sort(Comparator.comparing(LedgerEntry::getCreatedAt)
                    .thenComparing(LedgerEntry::getId, Comparator.nullsFirst(Comparator.naturalOrder())));
            detectRunningBalanceAnomalies(accountEntries, anomalies);
            detectOutliers(accountEntries, anomalies);
            detectBursts(accountEntries, anomalies);
        }

        Map<AnomalyType, Long> counts = new EnumMap<>(AnomalyType.class);
        for (Anomaly a : anomalies) {
            counts.merge(a.type(), 1L, Long::sum);
        }
        return new AnomalyReport(Instant.now(), entries.size(), anomalies.size(), counts, anomalies);
    }

    private void detectRunningBalanceAnomalies(List<LedgerEntry> entries, List<Anomaly> out) {
        BigDecimal running = BigDecimal.ZERO;
        LedgerEntry last = null;
        for (LedgerEntry entry : entries) {
            running = running.add(signed(entry));
            last = entry;
            if (running.compareTo(entry.getRunningBalanceAfter()) != 0) {
                out.add(anomaly(AnomalyType.RUNNING_BALANCE_MISMATCH, entry, null,
                        "Computed running balance " + running.toPlainString() + " but entry recorded "
                                + entry.getRunningBalanceAfter().toPlainString()));
            }
            if (entry.getAccount().getAccountType().isBalanceProtected() && running.signum() < 0) {
                out.add(anomaly(AnomalyType.NEGATIVE_BALANCE, entry, null,
                        "Running balance dropped below zero: " + running.toPlainString()));
            }
        }
        if (last != null && running.compareTo(last.getAccount().getBalance()) != 0) {
            out.add(anomaly(AnomalyType.BALANCE_MISMATCH, last, null,
                    "Balance derived from entries " + running.toPlainString() + " differs from account balance "
                            + last.getAccount().getBalance().toPlainString()));
        }
    }

    private void detectOutliers(List<LedgerEntry> entries, List<Anomaly> out) {
        Deque<BigDecimal> window = new ArrayDeque<>();
        for (LedgerEntry entry : entries) {
            if (window.size() >= Math.max(1, properties.minHistory())) {
                double[] values = window.stream().mapToDouble(BigDecimal::doubleValue).toArray();
                double mean = Arrays.stream(values).average().orElse(0);
                double variance = Arrays.stream(values).map(v -> (v - mean) * (v - mean)).average().orElse(0);
                double std = Math.sqrt(variance);
                double amount = entry.getAmount().doubleValue();
                double z = std == 0 ? (amount > mean ? MAX_SCORE : 0) : Math.min((amount - mean) / std, MAX_SCORE);
                if (z >= properties.outlierZScore()) {
                    out.add(anomaly(AnomalyType.LARGE_TRANSACTION, entry, Math.round(z * 100.0) / 100.0,
                            "Amount " + entry.getAmount().toPlainString() + " is far above the rolling average "
                                    + String.format("%.4f", mean) + " of the previous " + window.size() + " entries"));
                }
            }
            window.addLast(entry.getAmount());
            if (window.size() > properties.rollingWindow()) {
                window.removeFirst();
            }
        }
    }

    private void detectBursts(List<LedgerEntry> entries, List<Anomaly> out) {
        Deque<Instant> times = new ArrayDeque<>();
        int previousCount = 0;
        Duration window = Duration.ofSeconds(properties.burstWindowSeconds());
        for (LedgerEntry entry : entries) {
            Instant at = entry.getCreatedAt();
            times.addLast(at);
            while (times.peekFirst().isBefore(at.minus(window))) {
                times.removeFirst();
            }
            int count = times.size();
            if (count >= properties.burstCount() && previousCount < properties.burstCount()) {
                out.add(anomaly(AnomalyType.BURST_ACTIVITY, entry, (double) count,
                        count + " entries within " + properties.burstWindowSeconds() + " seconds"));
            }
            previousCount = count;
        }
    }

    // ------------------------------------------------------------------ daily summary

    public List<DailySummaryRow> dailySummary(int days) {
        Instant since = Instant.now().minus(Duration.ofDays(Math.max(1, days)));
        Map<SummaryKey, SummaryAccumulator> buckets = new TreeMap<>();
        for (LedgerEntry entry : entryRepository.findAllForAnalysis(POSTED)) {
            if (entry.getCreatedAt().isBefore(since)) {
                continue;
            }
            LedgerAccount account = entry.getAccount();
            SummaryKey key = new SummaryKey(entry.getCreatedAt().atZone(ZoneOffset.UTC).toLocalDate(),
                    account.getCurrency(), account.getAccountType());
            SummaryAccumulator acc = buckets.computeIfAbsent(key, k -> new SummaryAccumulator());
            acc.entryCount++;
            acc.transactionIds.add(entry.getTransaction().getId());
            if (entry.getEntrySide() == EntrySide.DEBIT) {
                acc.debit = acc.debit.add(entry.getAmount());
            } else {
                acc.credit = acc.credit.add(entry.getAmount());
            }
        }
        List<DailySummaryRow> rows = new ArrayList<>();
        for (Map.Entry<SummaryKey, SummaryAccumulator> e : buckets.entrySet()) {
            SummaryAccumulator a = e.getValue();
            rows.add(new DailySummaryRow(e.getKey().day, e.getKey().currency, e.getKey().type, a.entryCount,
                    a.transactionIds.size(), a.debit, a.credit, a.credit.subtract(a.debit)));
        }
        return rows;
    }

    // ------------------------------------------------------------------ helpers

    private static BigDecimal signed(LedgerEntry entry) {
        return entry.getEntrySide() == EntrySide.CREDIT ? entry.getAmount() : entry.getAmount().negate();
    }

    private static Anomaly anomaly(AnomalyType type, LedgerEntry entry, Double score, String detail) {
        LedgerAccount account = entry.getAccount();
        return new Anomaly(type, account.getId(), account.getAccountCode(), entry.getId(),
                entry.getTransaction() == null ? null : entry.getTransaction().getId(), entry.getAmount(), score,
                detail, entry.getCreatedAt());
    }

    private static final class SideTotals {
        private final String currency;
        private BigDecimal debits = BigDecimal.ZERO;
        private BigDecimal credits = BigDecimal.ZERO;

        private SideTotals(String currency) {
            this.currency = currency;
        }

        private void add(EntrySide side, BigDecimal amount) {
            if (side == EntrySide.DEBIT) {
                debits = debits.add(amount);
            } else {
                credits = credits.add(amount);
            }
        }

        private void addAll(BigDecimal d, BigDecimal c) {
            debits = debits.add(d);
            credits = credits.add(c);
        }
    }

    private record SummaryKey(LocalDate day, String currency, AccountType type) implements Comparable<SummaryKey> {
        @Override
        public int compareTo(SummaryKey other) {
            int c = day.compareTo(other.day);
            if (c != 0) {
                return c;
            }
            c = currency.compareTo(other.currency);
            return c != 0 ? c : type.compareTo(other.type);
        }
    }

    private static final class SummaryAccumulator {
        private long entryCount;
        private final Set<Long> transactionIds = new HashSet<>();
        private BigDecimal debit = BigDecimal.ZERO;
        private BigDecimal credit = BigDecimal.ZERO;
    }
}
