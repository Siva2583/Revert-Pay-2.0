package com.revertpay.escrow;

import com.revertpay.kafka.EscrowEvent;
import com.revertpay.kafka.EscrowOutboxWriter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EscrowTransitionService {

    private final EscrowStatusLogService logService;
    private final EscrowOutboxWriter outboxWriter;

    public EscrowTransitionService(
            EscrowStatusLogService logService,
            EscrowOutboxWriter outboxWriter) {
        this.logService = logService;
        this.outboxWriter = outboxWriter;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void transition(EscrowTransaction transaction,
                           EscrowStatus newStatus,
                           Long actorId,
                           String reason) throws InvalidTransitionException {
        EscrowStatus previousStatus = transaction.getStatus();

        if (!isValid(previousStatus, newStatus)) {
            throw new InvalidTransitionException(
                    "Invalid transition: " + previousStatus + " -> " + newStatus);
        }

        transaction.setStatus(newStatus);

        logService.logTransition(
                transaction,
                previousStatus,
                newStatus,
                actorId,
                reason);

        outboxWriter.record(EscrowEvent.transition(
                transaction.getId(),
                actorId,
                transaction.getBuyer().getId(),
                transaction.getSeller().getId(),
                transaction.getAmount(),
                previousStatus,
                newStatus));
    }

    private boolean isValid(EscrowStatus currentStatus, EscrowStatus newStatus) {
        return switch (currentStatus) {
            case PAYMENT_INITIATED ->
                    newStatus == EscrowStatus.CREATED
                            || newStatus == EscrowStatus.CANCELLED
                            || newStatus == EscrowStatus.EXPIRED;
            case CREATED -> newStatus == EscrowStatus.FUNDED;
            case FUNDED -> newStatus == EscrowStatus.SHIPPED;
            case SHIPPED ->
                    newStatus == EscrowStatus.RELEASED
                            || newStatus == EscrowStatus.UNDER_REVIEW;
            case UNDER_REVIEW ->
                    newStatus == EscrowStatus.RELEASED
                            || newStatus == EscrowStatus.REFUNDED;
            case CANCELLED, EXPIRED, RELEASED, REFUNDED -> false;
        };
    }
}