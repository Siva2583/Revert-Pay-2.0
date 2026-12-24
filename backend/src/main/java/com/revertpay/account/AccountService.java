package com.revertpay.account;

import com.revertpay.ledger.LedgerEntryRepository;
import com.revertpay.ledger.LedgerService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Optional;

@Service
public class AccountService {

    private static final String DEMO_FUNDING_ACCOUNT = "DEMO_FUNDING";
    private static final BigDecimal DEMO_FUNDING_SEED =
            new BigDecimal("1000000.00");
    private static final BigDecimal NEW_USER_STARTING_BALANCE =
            new BigDecimal("5000.00");

    private final AccountRepository acc_repo;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final LedgerService ledgerService;

    public AccountService(
            AccountRepository acc_repo,
            LedgerEntryRepository ledgerEntryRepository,
            LedgerService ledgerService
    ) {
        this.acc_repo = acc_repo;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.ledgerService = ledgerService;
    }

    public void createEscrowHoldingAccount() {
        System.out.println("========== ESCROW STARTUP CHECK ==========");

        boolean exists =
                acc_repo.existsByAccountNumber("ESCROW_HOLDING");

        System.out.println("ESCROW EXISTS: " + exists);

        if (!exists) {
            System.out.println("CREATING ESCROW ACCOUNT...");

            Account account = new Account();
            account.setOwnerType(OwnerType.SYSTEM);
            account.setOwnerId(0L);
            account.setAccountNumber("ESCROW_HOLDING");

            Account savedAccount = acc_repo.save(account);

            System.out.println(
                    "ESCROW CREATED WITH ID: " + savedAccount.getId()
            );
        } else {
            System.out.println("ESCROW ALREADY EXISTS");
        }

        System.out.println("==========================================");
    }


    @Transactional
    public void createDemoFundingAccount() {
        if (acc_repo.existsByAccountNumber(DEMO_FUNDING_ACCOUNT)) {
            return;
        }

        Account fundingAccount =
                new Account(OwnerType.SYSTEM, 0L, DEMO_FUNDING_ACCOUNT);
        Account savedFundingAccount = acc_repo.save(fundingAccount);

        ledgerService.doCredit(
                savedFundingAccount,
                DEMO_FUNDING_SEED,
                0L
        );

        System.out.println("DEMO FUNDING ACCOUNT SEEDED");
    }


    @Transactional
    public synchronized void fundPreviouslyUnfundedUserAccounts() {
        Account fundingAccount = acc_repo
                .findByAccountNumber(DEMO_FUNDING_ACCOUNT)
                .orElseThrow(() ->
                        new IllegalStateException(
                                "Demo funding account is missing"
                        )
                );

        for (Account userAccount : acc_repo.findByOwnerType(OwnerType.USER)) {
            if (ledgerEntryRepository
                    .findByAccountId(userAccount.getId())
                    .isEmpty()) {
                ensureDemoFundingBalance(fundingAccount);

                ledgerService.transfer(
                        fundingAccount,
                        userAccount,
                        NEW_USER_STARTING_BALANCE,
                        userAccount.getId()
                );

                System.out.println(
                        "RECOVERED UNFUNDED USER ACCOUNT "
                                + userAccount.getAccountNumber()
                );
            }
        }
    }

    private void ensureDemoFundingBalance(Account fundingAccount) {
        BigDecimal available =
                ledgerService.getBalance(fundingAccount.getId());

        if (available.compareTo(NEW_USER_STARTING_BALANCE) < 0) {
            BigDecimal topUp =
                    NEW_USER_STARTING_BALANCE.subtract(available);

            ledgerService.doCredit(
                    fundingAccount,
                    topUp,
                    0L
            );

            System.out.println(
                    "DEMO FUNDING ACCOUNT TOPPED UP FOR SIGNUP"
            );
        }
    }

    public Optional<Account> findByAccountNumber(String accountNumber) {
        return acc_repo.findByAccountNumber(accountNumber);
    }

    public Account saveAccount(Account account) {
        return acc_repo.save(account);
    }

    @Transactional
    public synchronized Account createAccount(
            OwnerType ownerType,
            Long ownerId,
            String accountNumber
    ) {
        System.out.println("CREATE ACCOUNT METHOD HIT");

        Account account = new Account();
        account.setOwnerType(ownerType);
        account.setOwnerId(ownerId);
        account.setAccountNumber(accountNumber);

        Account savedAccount = acc_repo.save(account);

        System.out.println(
                "ACCOUNT SAVED WITH ID: " + savedAccount.getId()
        );

        if (ownerType == OwnerType.USER) {
            Account demoFundingAccount = acc_repo
                    .findByAccountNumber(DEMO_FUNDING_ACCOUNT)
                    .orElseThrow(() ->
                            new IllegalStateException(
                                    "DEMO_FUNDING account not found"
                            )
                    );

            ensureDemoFundingBalance(demoFundingAccount);

            ledgerService.transfer(
                    demoFundingAccount,
                    savedAccount,
                    NEW_USER_STARTING_BALANCE,
                    savedAccount.getId()
            );

            System.out.println(
                    "INITIAL FUNDING: ₹5000 CREDITED TO ACCOUNT "
                            + savedAccount.getAccountNumber()
            );
        }

        return savedAccount;
    }
}