package com.example.ledger.repository;

import com.example.ledger.domain.LedgerEntry;
import com.example.ledger.domain.TransactionStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    Page<LedgerEntry> findByAccountId(Long accountId, Pageable pageable);

    @Query("""
            select e from LedgerEntry e
              join fetch e.account a
              join fetch e.transaction t
             where t.status in :statuses
             order by a.id asc, e.createdAt asc, e.id asc
            """)
    List<LedgerEntry> findAllForAnalysis(@Param("statuses") Collection<TransactionStatus> statuses);

    @Query("""
            select new com.example.ledger.repository.TransactionSideTotal(t.id, t.currency, e.entrySide, sum(e.amount))
              from LedgerEntry e join e.transaction t
             where t.status in :statuses
             group by t.id, t.currency, e.entrySide
            """)
    List<TransactionSideTotal> totalsByTransactionAndSide(@Param("statuses") Collection<TransactionStatus> statuses);

    @Query("""
            select new com.example.ledger.repository.AccountSideTotal(a.id, e.entrySide, sum(e.amount))
              from LedgerEntry e join e.account a
             group by a.id, e.entrySide
            """)
    List<AccountSideTotal> totalsByAccountAndSide();
}
