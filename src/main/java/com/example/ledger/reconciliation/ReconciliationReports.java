package com.example.ledger.reconciliation;

import com.example.ledger.domain.AccountType;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Response models for the reconciliation API. */
public final class ReconciliationReports {

    private ReconciliationReports() {
    }

    public enum AnomalyType {
        NEGATIVE_BALANCE,
        RUNNING_BALANCE_MISMATCH,
        BALANCE_MISMATCH,
        LARGE_TRANSACTION,
        BURST_ACTIVITY
    }

    public record CurrencyTotals(String currency, BigDecimal totalDebits, BigDecimal totalCredits,
                                 BigDecimal difference, boolean balanced) {
    }

    public record UnbalancedTransaction(Long transactionId, String currency, BigDecimal totalDebits,
                                        BigDecimal totalCredits, BigDecimal difference) {
    }

    public record TrialBalanceReport(Instant generatedAt, boolean balanced, long transactionsChecked,
                                     List<CurrencyTotals> currencyTotals,
                                     List<UnbalancedTransaction> unbalancedTransactions) {
    }

    public record BalanceDrift(Long accountId, String accountCode, String currency, BigDecimal recordedBalance,
                               BigDecimal derivedBalance, BigDecimal drift) {
    }

    public record BalanceIntegrityReport(Instant generatedAt, boolean consistent, int accountsChecked,
                                         List<BalanceDrift> drifts) {
    }

    public record Anomaly(AnomalyType type, Long accountId, String accountCode, Long entryId, Long transactionId,
                          BigDecimal amount, Double score, String detail, Instant occurredAt) {
    }

    public record AnomalyReport(Instant generatedAt, int entriesAnalysed, int anomalyCount,
                                Map<AnomalyType, Long> countsByType, List<Anomaly> anomalies) {
    }

    public record DailySummaryRow(LocalDate day, String currency, AccountType accountType, long entryCount,
                                  long transactionCount, BigDecimal debitTotal, BigDecimal creditTotal,
                                  BigDecimal netFlow) {
    }

    public record ReconciliationSummary(Instant generatedAt, boolean healthy, long transactionCount,
                                        boolean ledgerBalanced, int unbalancedTransactions, int driftedAccounts,
                                        int anomalyCount, Map<AnomalyType, Long> anomaliesByType,
                                        List<CurrencyTotals> currencyTotals) {
    }
}
