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
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves the resume claim: "automated tests asserting debits equal credits across
 * <b>fund</b>, <b>release</b> and <b>refund</b> workflows".
 *
 * <p>Every money movement is modelled as it occurs in the system, and the <b>double-entry
 * invariant</b> is asserted for each transfer:
 *
 * <ul>
 *   <li>exactly one DEBIT and one CREDIT per movement</li>
 *   <li>the two amounts are equal</li>
 *   <li>the two sides belong to the correct accounts (direction is not reversed)</li>
 *   <li>the transfers written by this test net to zero</li>
 * </ul>
 *
 * <p><b>The invariant applies to transfers, not to funding.</b> A transfer moves value
 * between two accounts and therefore always writes a debit and a credit of equal size. A
 * {@code doCredit} is the opposite: it creates value that has no counterparty, which is
 * exactly what a deposit does. That is why {@link #seed} deliberately writes a one-sided
 * credit, and why {@link #assertNetZeroFor} is only ever given <i>transfer</i> reference
 * ids. Asserting net-zero across a seed too would be asserting that money cannot be
 * deposited, which is not the invariant this class exists to protect.
 *
 * <p><b>Why the net-zero check is scoped to reference ids rather than the whole table.</b>
 * The test profile's H2 URL carries {@code DB_CLOSE_DELAY=-1}, so all test classes in the
 * JVM share one schema, and several of them seed balances by design. A check over
 * {@code findAll()} would measure their fixtures rather than this class's logic.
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
    private Account mint;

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

        // Stands in for the outside world. A deposit is modelled as a credit here with no
        // matching debit, which is what makes it a deposit.
        mint = accountRepository.saveAndFlush(
                new Account(OwnerType.SYSTEM, 900_003L, "TEST-MINT-" + suffix));
    }

    /**
     * Funds {@code target} from outside the ledger.
     *
     * <p>The single CREDIT is intentional: external money has no counterparty account, so
     * these rows are excluded from {@link #assertNetZeroFor} by passing only transfer
     * reference ids to it.
     */
    private void seed(Account target, BigDecimal amount, long referenceId) {
        ledgerService.doCredit(target, amount, referenceId);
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

    /**
     * Sums credits minus debits over the given <b>transfer</b> reference ids and asserts zero.
     *
     * <p>Pass only reference ids produced by {@code transfer}. Seeding reference ids must be
     * excluded: a deposit is one-sided by nature and would make the sum non-zero without
     * anything being wrong.
     */
    private void assertNetZeroFor(long... transferReferenceIds) {
        List<Long> wanted = Arrays.stream(transferReferenceIds).boxed().toList();

        BigDecimal sum = ledgerEntryRepository.findAll().stream()
                .filter(e -> wanted.contains(e.getReference_id()))
                .map(e -> e.getType() == Type.CREDIT ? e.getAmount() : e.getAmount().negate())
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        assertThat(sum)
                .as("transfers must net to zero, refs=" + wanted)
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Nested
    @DisplayName("FUND — buyer -> ESCROW_HOLDING")
    class FundWorkflow {

        @Test
        @DisplayName("funding escrow writes one debit on the buyer and one credit on holding")
        void fundIsBalanced() {
            long seedRef = Math.abs(System.nanoTime());
            long fundRef = seedRef + 1;
            BigDecimal amount = new BigDecimal("1000.00");

            tx.executeWithoutResult(status -> {
                seed(buyer, amount, seedRef);
                ledgerService.transfer(buyer, holding, amount, fundRef);
            });

            assertBalancedMovement(fundRef, buyer, holding);
            assertNetZeroFor(fundRef);
        }
    }

    @Nested
    @DisplayName("RELEASE — ESCROW_HOLDING -> seller")
    class ReleaseWorkflow {

        @Test
        @DisplayName("releasing escrow writes one debit on holding and one credit on the seller")
        void releaseIsBalanced() {
            long seedRef = Math.abs(System.nanoTime());
            long fundRef = seedRef + 1;
            long releaseRef = seedRef + 2;
            BigDecimal amount = new BigDecimal("750.50");

            tx.executeWithoutResult(status -> {
                seed(buyer, amount, seedRef);
                ledgerService.transfer(buyer, holding, amount, fundRef);      // fund
                ledgerService.transfer(holding, seller, amount, releaseRef);  // release
            });

            assertBalancedMovement(releaseRef, holding, seller);
            assertNetZeroFor(fundRef, releaseRef);
        }
    }

    @Nested
    @DisplayName("REFUND — ESCROW_HOLDING -> buyer")
    class RefundWorkflow {

        @Test
        @DisplayName("refunding escrow writes one debit on holding and one credit back to the buyer")
        void refundIsBalanced() {
            long seedRef = Math.abs(System.nanoTime());
            long fundRef = seedRef + 1;
            long refundRef = seedRef + 2;
            BigDecimal amount = new BigDecimal("321.99");

            tx.executeWithoutResult(status -> {
                seed(buyer, amount, seedRef);
                ledgerService.transfer(buyer, holding, amount, fundRef);       // fund
                ledgerService.transfer(holding, buyer, amount, refundRef);     // REFUND
            });

            // Measured after the deposit: the point is that the fund/refund round trip
            // leaves the buyer where the deposit put them, not where they started.
            BigDecimal buyerBalanceAfter = tx.execute(s ->
                    ledgerService.getBalance(buyer.getId()));

            assertBalancedMovement(refundRef, holding, buyer);

            assertThat(buyerBalanceAfter)
                    .as("a refund must restore the amount that funding removed")
                    .isEqualByComparingTo(amount);

            assertNetZeroFor(fundRef, refundRef);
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
            long seedRef = Math.abs(System.nanoTime());
            long fundRef = seedRef + 1;

            tx.executeWithoutResult(status -> {
                seed(buyer, new BigDecimal("100"), seedRef);
                // 100.000 has different scale but identical value — must be accepted
                ledgerService.transfer(buyer, holding, new BigDecimal("100.000"), fundRef);
            });

            BigDecimal remainingBalance =
                    tx.execute(s -> ledgerService.getBalance(buyer.getId()));

            assertThat(remainingBalance).isEqualByComparingTo(BigDecimal.ZERO);

            assertNetZeroFor(fundRef);
        }
    }
}