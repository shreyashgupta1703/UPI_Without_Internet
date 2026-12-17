package com.demo.upimesh.model;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Optional;

public interface AccountRepository extends JpaRepository<Account, String> {

    /**
     * Takes a row-level lock (SELECT ... FOR UPDATE) held until the surrounding transaction ends.
     * Settlement calls this for both accounts in sorted VPA order, so concurrent transfers in
     * opposite directions cannot deadlock. Must be called inside a transaction.
     */
    @Query(value = "SELECT vpa FROM accounts WHERE vpa = :vpa FOR UPDATE", nativeQuery = true)
    Optional<String> lockByVpa(@Param("vpa") String vpa);

    /**
     * Atomic conditional debit: the balance check and the write are ONE statement, so two concurrent
     * debits can never both pass the check. Returns 0 when funds are insufficient (nothing changed).
     * The database CHECK (balance >= 0) is the last line of defence.
     */
    @Modifying(flushAutomatically = true)
    @Query("update Account a set a.balance = a.balance - :amount, a.version = a.version + 1 "
            + "where a.vpa = :vpa and a.balance >= :amount")
    int debitIfSufficient(@Param("vpa") String vpa, @Param("amount") BigDecimal amount);

    @Modifying(flushAutomatically = true)
    @Query("update Account a set a.balance = a.balance + :amount, a.version = a.version + 1 where a.vpa = :vpa")
    int credit(@Param("vpa") String vpa, @Param("amount") BigDecimal amount);
}
