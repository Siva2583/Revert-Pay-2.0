package com.revertpay.account;

import com.revertpay.ledger.LedgerEntry;
import com.revertpay.ledger.LedgerEntryRepository;
import com.revertpay.ledger.Type;
import jakarta.annotation.PostConstruct;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

@RestController
@RequestMapping("/api/accounts")
public class AccountController {

    private final AccountService accountService;
    private final LedgerEntryRepository ledgerEntryRepository;

    public AccountController(
            AccountService accountService,
            LedgerEntryRepository ledgerEntryRepository
    ) {
        this.accountService = accountService;
        this.ledgerEntryRepository = ledgerEntryRepository;
    }

    @PostConstruct
    public void init() {
        System.out.println("ACCOUNT CONTROLLER CREATED");
    }

    @GetMapping("/{acc_no}")
    @PreAuthorize("@resourceOwnershipService.isAccountOwner(#accNo, authentication)")
    public Optional<Account> findAcc(@PathVariable("acc_no") String accNo) {
        return accountService.findByAccountNumber(accNo);
    }

    @GetMapping("/{acc_no}/ledger")
    @PreAuthorize("@resourceOwnershipService.isAccountOwner(#accNo, authentication)")
    public List<LedgerEntry> getLedger(@PathVariable("acc_no") String accNo) {
        Account account = accountService.findByAccountNumber(accNo)
                .orElseThrow(() -> new RuntimeException("Account not found"));

        return ledgerEntryRepository.findByAccountId(account.getId());
    }

    @GetMapping("/{acc_no}/balance")
    @PreAuthorize("@resourceOwnershipService.isAccountOwner(#accNo, authentication)")
    public BigDecimal findBalance(@PathVariable("acc_no") String accNo) {
        Account account = accountService.findByAccountNumber(accNo)
                .orElseThrow(() -> new RuntimeException("Account not found"));

        List<LedgerEntry> entries =
                ledgerEntryRepository.findByAccountId(account.getId());

        BigDecimal debit = BigDecimal.ZERO;
        BigDecimal credit = BigDecimal.ZERO;

        for (LedgerEntry entry : entries) {
            if (entry.getType() == Type.DEBIT) {
                debit = debit.add(entry.getAmount());
            } else {
                credit = credit.add(entry.getAmount());
            }
        }

        return credit.subtract(debit);
    }

    @PostMapping("/new")
    @PreAuthorize("hasRole('ADMIN')")
    public Account saveAccount(@RequestBody Account account) {
        return accountService.saveAccount(account);
    }
}