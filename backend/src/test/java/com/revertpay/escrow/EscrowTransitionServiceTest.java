package com.revertpay.escrow;

import com.revertpay.kafka.EscrowOutboxWriter;
import com.revertpay.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class EscrowTransitionServiceTest {

    @Mock
    private EscrowStatusLogService logService;

    @Mock
    private EscrowOutboxWriter outboxWriter;

    private EscrowTransitionService transitionService;

    private static final Map<EscrowStatus, Set<EscrowStatus>> VALID_TRANSITIONS = Map.of(
            EscrowStatus.PAYMENT_INITIATED,
            EnumSet.of(EscrowStatus.CREATED, EscrowStatus.CANCELLED, EscrowStatus.EXPIRED),
            EscrowStatus.CREATED, EnumSet.of(EscrowStatus.FUNDED),
            EscrowStatus.FUNDED, EnumSet.of(EscrowStatus.SHIPPED),
            EscrowStatus.SHIPPED,
            EnumSet.of(EscrowStatus.RELEASED, EscrowStatus.UNDER_REVIEW),
            EscrowStatus.UNDER_REVIEW,
            EnumSet.of(EscrowStatus.RELEASED, EscrowStatus.REFUNDED),
            EscrowStatus.CANCELLED, EnumSet.noneOf(EscrowStatus.class),
            EscrowStatus.EXPIRED, EnumSet.noneOf(EscrowStatus.class),
            EscrowStatus.RELEASED, EnumSet.noneOf(EscrowStatus.class),
            EscrowStatus.REFUNDED, EnumSet.noneOf(EscrowStatus.class)
    );

    @BeforeEach
    void setUp() {
        transitionService = new EscrowTransitionService(logService, outboxWriter);
    }

    private EscrowTransaction transaction(EscrowStatus status) {
        EscrowTransaction transaction = new EscrowTransaction();
        transaction.setId(99L);
        transaction.setStatus(status);
        transaction.setAmount(BigDecimal.TEN);

        User buyer = new User();
        buyer.setId(10L);
        transaction.setBuyer(buyer);

        User seller = new User();
        seller.setId(20L);
        transaction.setSeller(seller);

        return transaction;
    }

    @Test
    void allValidTransitionsSucceedAndWriteLogAndOutboxEvent()
            throws InvalidTransitionException {
        for (Map.Entry<EscrowStatus, Set<EscrowStatus>> entry
                : VALID_TRANSITIONS.entrySet()) {
            EscrowStatus from = entry.getKey();

            for (EscrowStatus to : entry.getValue()) {
                EscrowTransaction tx = transaction(from);

                transitionService.transition(tx, to, 1L, "valid");

                assertThat(tx.getStatus()).isEqualTo(to);
                verify(logService).logTransition(tx, from, to, 1L, "valid");
            }
        }

        verify(outboxWriter, org.mockito.Mockito.times(9)).record(any());
    }

    @Test
    void invalidTransitionsDoNotChangeStateOrWriteOutboxEvent() {
        for (EscrowStatus from : EscrowStatus.values()) {
            Set<EscrowStatus> allowed = VALID_TRANSITIONS.getOrDefault(
                    from, EnumSet.noneOf(EscrowStatus.class));

            for (EscrowStatus to : EscrowStatus.values()) {
                if (allowed.contains(to)) {
                    continue;
                }

                EscrowTransaction tx = transaction(from);

                assertThatThrownBy(
                        () -> transitionService.transition(tx, to, 1L, "invalid"))
                        .isInstanceOf(InvalidTransitionException.class);
                assertThat(tx.getStatus()).isEqualTo(from);
            }
        }

        verify(outboxWriter, never()).record(any());
    }
}