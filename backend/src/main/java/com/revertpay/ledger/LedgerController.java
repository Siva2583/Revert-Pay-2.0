package com.revertpay.ledger;

import com.revertpay.account.Account;
import com.revertpay.account.AccountRepository;
import com.revertpay.dto.TransferRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

@RestController
@RequestMapping("/api/auth")
public class LedgerController {

    private final AccountRepository accountRepository;
    private final LedgerService ledgerService;

    public LedgerController(
            AccountRepository accountRepository,
            LedgerService ledgerService
    ) {
        this.accountRepository = accountRepository;
        this.ledgerService = ledgerService;
    }

    @PostMapping("/transfer")
    @PreAuthorize(
            "@resourceOwnershipService.isAccountOwner(#transferRequest.account1, authentication)"
    )
    public String transfer(@RequestBody TransferRequest transferRequest) {
        String sourceAccountNumber = transferRequest.getAccount1();
        String destinationAccountNumber = transferRequest.getAccount2();
        BigDecimal amount = transferRequest.getAmount();
        Long referenceId = transferRequest.getReferenceId();

        Account sourceAccount = accountRepository
                .findByAccountNumber(sourceAccountNumber)
                .orElseThrow(() -> new RuntimeException("From account not found"));

        Account destinationAccount = accountRepository
                .findByAccountNumber(destinationAccountNumber)
                .orElseThrow(() -> new RuntimeException("To account not found"));

        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            return "Enter valid Amount!!";
        }

        if (sourceAccountNumber.equals(destinationAccountNumber)) {
            return "Enter different Account number!!";
        }

        ledgerService.transfer(
                sourceAccount,
                destinationAccount,
                amount,
                referenceId
        );

        return "Successful transfer!!!";
    }
}