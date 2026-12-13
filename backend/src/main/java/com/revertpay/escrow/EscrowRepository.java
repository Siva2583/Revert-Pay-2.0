package com.revertpay.escrow;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface EscrowRepository extends JpaRepository<EscrowTransaction,Long> {
    Optional<EscrowTransaction> findByIdempotencyKey(String idempotencyKey);
    //Optional<EscrowTransaction> findBy
    List<EscrowTransaction> findByStatusAndAutoReleaseAtLessThanEqual(
            EscrowStatus status,
            LocalDateTime time
    );
    List<EscrowTransaction> findByBuyerId(Long buyerId);

    List<EscrowTransaction> findBySellerId(Long sellerId);

    // NOTE: do NOT add `EscrowTransaction findById(long escrowId);` here.
    // It shadows JpaRepository's `Optional<EscrowTransaction> findById(Long)` with a
    // primitive-long overload, and Java then picks the overload from the *static type*
    // of the argument: a `long` literal binds to the raw-entity version (which returns
    // null instead of an empty Optional), while a declared `Long` binds to the Optional.
    // Every call site in this codebase uses .orElseThrow()/.map() and therefore needs the
    // Optional overload; the extra one only creates a null-returning trap.
    List<EscrowTransaction> findByStatus(EscrowStatus status);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM EscrowTransaction e WHERE e.id = :id")
    Optional<EscrowTransaction> findByIdForUpdate(@Param("id") Long id);
    



}
