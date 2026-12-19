package com.revertpay.escrow;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Component
public class EscrowScheduler {

    private final EscrowRepository escrowRepository;
    private final EscrowService escrowService;

    public EscrowScheduler(
            EscrowRepository escrowRepository,
            EscrowService escrowService
    ) {
        this.escrowRepository = escrowRepository;
        this.escrowService = escrowService;
    }

    @Scheduled(fixedRate = 5000)
    public void autoReleaseEscrows() {
        List<EscrowTransaction> transactions =
                escrowRepository.findByStatusAndAutoReleaseAtLessThanEqual(
                        EscrowStatus.SHIPPED,
                        LocalDateTime.now()
                );

        for (EscrowTransaction transaction : transactions) {
            try {
                escrowService.autoReleaseEscrow(transaction.getId());
            } catch (Exception e) {
                // A failed escrow is retried during a later scheduled run.
            }
        }
    }

    @Scheduled(fixedRate = 5000)
    public void expireEscrows() {
        List<EscrowTransaction> transactions =
                escrowRepository.findByStatusAndConfirmationDeadlineLessThanEqual(
                        EscrowStatus.PAYMENT_INITIATED,
                        LocalDateTime.now()
                );

        for (EscrowTransaction transaction : transactions) {
            try {
                escrowService.checkExpiry(transaction.getId());
            } catch (Exception e) {
                // A failed expiry check is retried during a later scheduled run.
            }
        }
    }
}