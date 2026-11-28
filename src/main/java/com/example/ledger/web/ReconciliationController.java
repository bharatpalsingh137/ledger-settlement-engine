package com.example.ledger.web;

import com.example.ledger.reconciliation.ReconciliationReports.AnomalyReport;
import com.example.ledger.reconciliation.ReconciliationReports.BalanceIntegrityReport;
import com.example.ledger.reconciliation.ReconciliationReports.DailySummaryRow;
import com.example.ledger.reconciliation.ReconciliationReports.ReconciliationSummary;
import com.example.ledger.reconciliation.ReconciliationReports.TrialBalanceReport;
import com.example.ledger.reconciliation.ReconciliationService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Read-only reconciliation endpoints. Access (ROLE_AUDITOR / ROLE_ADMIN) is enforced in SecurityConfig. */
@RestController
@RequestMapping("/api/reconciliation")
public class ReconciliationController {

    private final ReconciliationService reconciliationService;

    public ReconciliationController(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @GetMapping("/summary")
    public ReconciliationSummary summary() {
        return reconciliationService.summary();
    }

    @GetMapping("/trial-balance")
    public TrialBalanceReport trialBalance() {
        return reconciliationService.trialBalance();
    }

    @GetMapping("/balance-integrity")
    public BalanceIntegrityReport balanceIntegrity() {
        return reconciliationService.balanceIntegrity();
    }

    @GetMapping("/anomalies")
    public AnomalyReport anomalies() {
        return reconciliationService.anomalies();
    }

    @GetMapping("/daily-summary")
    public List<DailySummaryRow> dailySummary(@RequestParam(defaultValue = "30") int days) {
        return reconciliationService.dailySummary(Math.min(Math.max(days, 1), 365));
    }
}
