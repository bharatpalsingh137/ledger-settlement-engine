package com.example.ledger.repository;

import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.LedgerAccount;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface LedgerAccountRepository extends JpaRepository<LedgerAccount, Long> {

    Optional<LedgerAccount> findByAccountCode(String accountCode);

    boolean existsByAccountCode(String accountCode);

    List<LedgerAccount> findByOwnerIdOrderByIdAsc(Long ownerId);

    List<LedgerAccount> findAllByOrderByIdAsc();

    Optional<LedgerAccount> findFirstByAccountTypeAndCurrencyOrderByIdAsc(AccountType accountType, String currency);

    /** SELECT ... FOR UPDATE. Callers MUST invoke this in ascending id order to avoid deadlocks. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from LedgerAccount a where a.id = :id")
    Optional<LedgerAccount> findByIdForUpdate(@Param("id") Long id);
}
