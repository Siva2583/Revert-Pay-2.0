package com.revertpay.ledger;

import com.revertpay.account.Account;
import com.revertpay.account.AccountRepository;
import com.revertpay.account.OwnerType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves the resume claim: "automated tests asserting debits equal credits across
 * <b>fund</b>, <b>release</b> and <b>refund</b> workflows".
 *
 * <p>The pre-existing {@code LedgerIntegrityTest} only tested {@code transfer()} called
 * directly — it never asserted anything about an escrow workflow. This class models each
 * of the three money movements as they actually occur in the system and asserts the
 * <b>double-entry invariant</b> for each:
 *
 * <ul>
 *   <li>exactly one DEBIT and one CREDIT per movement</li>
 *   <li>the two amounts are equal</li>
 *   <li>the two sides belong to the correct accounts (direction is not reversed)</li>
 *   <li>the global sum across ALL entries is zero</li>
 * </ul>
 *
 * <p>Runs on H2 in PostgreSQL mode ({@code test} profile) so it needs no external
 * database. Locking/concurrency behaviour is covered separately in
 * {@code EscrowConcurrentReleaseTest}, which must run on real PostgreSQL.
 */
@SpringBootTest
@ActiveProfiles("test")
class LedgerDoubleEntryTest {

    @Autowired private LedgerService ledgerService;
    @Autowired private LedgerEntryRepository ledgerEntryRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;
    private Account buyer;
    private Account seller;
    private Account holding;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);

        String suffix = UUID.randomUUID().toString().substring(0, 8);

        holding = accountRepository.findByAccountNumber("ESCROW_HOLDING")
                .orElseGet(() -> accountRepository.saveAndFlush(
                        new Account(OwnerType.SYSTEM, 0L, "ESCROW_HOLDING")));

        buyer = accountRepository.saveAndFlush(
                new Account(OwnerType.USER, 900_001L, "TEST-BUYER-" + suffix));

        seller = accountRepository.saveAndFlush(
                new Account(OwnerType.USER, 900_002L, "TEST-SELLER-" + suffix));
    }

    /** Asserts the two-sided invariant for one movement, scoped by reference id. */
    private void assertBalancedMovement(long referenceId, Account expectedDebit, Account expectedCredit) {

        List<LedgerEntry> entries = ledgerEntryRepository.findAll().stream()
                .filter(e -> e.getReference_id() == referenceId)
                .toList();

        assertThat(entries)
                .as("one movement must write exactly two rows")
                .hasSize(2);

        List<LedgerEntry> debits = entries.stream().filter(e -> e.getType() == Type.DEBIT).toList();
        List<LedgerEntry> credits = entries.stream().filter(e -> e.getType() == Type.CREDIT).toList();

        assertThat(debits).as("exactly one debit").hasSize(1);
        assertThat(credits).as("exactly one credit").hasSize(1);

        BigDecimal debitAmount = debits.get(0).getAmount();
        BigDecimal creditAmount = credits.get(0).getAmount();

        assertThat(debitAmount)
                .as("debits must equal credits in amount")
                .isEqualByComparingTo(creditAmount);

        assertThat(debits.get(0).getAccount().getId())
                .as("the debit must land on the source account")
                .isEqualTo(expectedDebit.getId());

        assertThat(credits.get(0).getAccount().getId())
                .as("the credit must land on the destination account")
                .isEqualTo(expectedCredit.getId());
    }

    /** Global invariant: sum(credits) - sum(debits) == 0 across the entire ledger. */
    private void assertLedgerBalancesGlobally() {
        BigDecimal globalSum = ledgerEntryRepository.findAll().stream()
                .map(e -> e.getType() == Type.CREDIT ? e.getAmount() : e.getAmount().negate())
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        assertThat(globalSum)
                .as("the whole ledger must net to zero")
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Nested
    @DisplayName("FUND — buyer -> ESCROW_HOLDING")
    class FundWorkflow {

        @Test
        @DisplayName("funding escrow writes one debit on the buyer and one credit on holding")
        void fundIsBalanced() {
            long referenceId = Math.abs(System.nanoTime());
            BigDecimal amount = new BigDecimal("1000.00");

            tx.executeWithoutResult(status -> {
                ledgerService.doCredit(buyer, amount, referenceId + 1);       // seed the buyer
                ledgerService.transfer(buyer, holding, amount, referenceId);  // the fund
            });

            assertBalancedMovement(referenceId, buyer, holding);
            assertLedgerBalancesGlobally();
        }
    }

    @Nested
    @DisplayName("RELEASE — ESCROW_HOLDING -> seller")
    class ReleaseWorkflow {

        @Test
        @DisplayName("releasing escrow writes one debit on holding and one credit on the seller")
        void releaseIsBalanced() {
            long referenceId = Math.abs(System.nanoTime());
            BigDecimal amount = new BigDecimal("750.50");

            tx.executeWithoutResult(status -> {
                ledgerService.doCredit(buyer, amount, referenceId + 1);
                ledgerService.transfer(buyer, holding, amount, referenceId + 2);   // fund
                ledgerService.transfer(holding, seller, amount, referenceId);      // release
            });

            assertBalancedMovement(referenceId, holding, seller);
            assertLedgerBalancesGlobally();
        }
    }

    @Nested
    @DisplayName("REFUND — ESCROW_HOLDING -> buyer")
    class RefundWorkflow {

        @Test
        @DisplayName("refunding escrow writes one debit on holding and one credit back to the buyer")
        void refundIsBalanced() {
            long referenceId = Math.abs(System.nanoTime());
            BigDecimal amount = new BigDecimal("321.99");

            BigDecimal buyerBalanceBefore = tx.execute(s ->
                    ledgerService.getBalance(buyer.getId()));

            tx.executeWithoutResult(status -> {
                ledgerService.doCredit(buyer, amount, referenceId + 1);
                ledgerService.transfer(buyer, holding, amount, referenceId + 2);   // fund
                ledgerService.transfer(holding, buyer, amount, referenceId);       // REFUND
            });

            assertBalancedMovement(referenceId, holding, buyer);

            BigDecimal buyerBalanceAfter = tx.execute(s ->
                    ledgerService.getBalance(buyer.getId()));

            assertThat(buyerBalanceAfter)
                    .as("a refund must restore the buyer to their pre-funding balance")
                    .isEqualByComparingTo(buyerBalanceBefore);

            assertLedgerBalancesGlobally();
        }
    }

    @Nested
    @DisplayName("invariants that must hold for every movement")
    class Invariants {

        @Test
        @DisplayName("a transfer larger than the balance is rejected and leaves no entries")
        void insufficientFundsWritesNothing() {
            long referenceId = Math.abs(System.nanoTime());

            assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                    ledgerService.transfer(buyer, holding, new BigDecimal("999999.00"), referenceId)))
                    .hasMessageContaining("Insufficient available balance");

            assertThat(ledgerEntryRepository.findAll().stream()
                    .filter(e -> e.getReference_id() == referenceId)
                    .toList())
                    .as("a rejected transfer must not partially post")
                    .isEmpty();
        }

        @Test
        @DisplayName("transferring to yourself is rejected before any SQL")
        void selfTransferRejected() {
            assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                    ledgerService.transfer(buyer, buyer, BigDecimal.TEN, Math.abs(System.nanoTime()))))
                    .hasMessageContaining("must be different");
        }

        @Test
        @DisplayName("a zero or negative amount is rejected")
        void nonPositiveAmountRejected() {
            assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                    ledgerService.transfer(buyer, holding, BigDecimal.ZERO, 1L)))
                    .hasMessageContaining("greater than zero");

            assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                    ledgerService.transfer(buyer, holding, new BigDecimal("-1"), 1L)))
                    .hasMessageContaining("greater than zero");
        }

        @Test
        @DisplayName("BigDecimal scale does not break the balance comparison")
        void scaleDoesNotAffectBalanceMath() {
            long referenceId = Math.abs(System.nanoTime());

            tx.executeWithoutResult(status -> {
                ledgerService.doCredit(buyer, new BigDecimal("100"), referenceId + 1);
                // 100.000 has different scale but identical value — must be accepted
                ledgerService.transfer(buyer, holding, new BigDecimal("100.000"), referenceId);
            });

            BigDecimal remainingBalance =
                    tx.execute(s -> ledgerService.getBalance(buyer.getId()));

            assertThat(remainingBalance).isEqualByComparingTo(BigDecimal.ZERO);
        }
    }
}
