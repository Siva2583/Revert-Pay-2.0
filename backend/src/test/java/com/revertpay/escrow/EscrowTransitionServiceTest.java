package com.revertpay.escrow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class EscrowTransitionServiceTest {

    @Mock
    private EscrowStatusLogService logService;

    private EscrowTransitionService transitionService;

    private static final Map<EscrowStatus, Set<EscrowStatus>> VALID_TRANSITIONS = Map.of(
            EscrowStatus.PAYMENT_INITIATED, EnumSet.of(EscrowStatus.CREATED, EscrowStatus.CANCELLED, EscrowStatus.EXPIRED),
            EscrowStatus.CREATED, EnumSet.of(EscrowStatus.FUNDED),
            EscrowStatus.FUNDED, EnumSet.of(EscrowStatus.SHIPPED),
            EscrowStatus.SHIPPED, EnumSet.of(EscrowStatus.RELEASED, EscrowStatus.UNDER_REVIEW),
            EscrowStatus.UNDER_REVIEW, EnumSet.of(EscrowStatus.RELEASED, EscrowStatus.REFUNDED),
            EscrowStatus.CANCELLED, EnumSet.noneOf(EscrowStatus.class),
            EscrowStatus.EXPIRED, EnumSet.noneOf(EscrowStatus.class),
            EscrowStatus.RELEASED, EnumSet.noneOf(EscrowStatus.class),
            EscrowStatus.REFUNDED, EnumSet.noneOf(EscrowStatus.class)
    );

    @BeforeEach
    void setUp() {
        transitionService = new EscrowTransitionService(logService);
    }

    @Test
    void allValidTransitionsSucceedAndLog() throws InvalidTransitionException {
        for (Map.Entry<EscrowStatus, Set<EscrowStatus>> entry : VALID_TRANSITIONS.entrySet()) {
            EscrowStatus from = entry.getKey();
            for (EscrowStatus to : entry.getValue()) {
                EscrowTransaction tx = new EscrowTransaction();
                tx.setStatus(from);

                transitionService.transition(tx, to, 1L, "valid");

                assertThat(tx.getStatus()).isEqualTo(to);
                verify(logService).logTransition(tx, from, to, 1L, "valid");
            }
        }
    }

    @Test
    void allInvalidTransitionsThrowInvalidTransitionException() {
        for (EscrowStatus from : EscrowStatus.values()) {
            Set<EscrowStatus> allowed = VALID_TRANSITIONS.getOrDefault(from, EnumSet.noneOf(EscrowStatus.class));
            for (EscrowStatus to : EscrowStatus.values()) {
                if (allowed.contains(to)) {
                    continue;
                }
                EscrowTransaction tx = new EscrowTransaction();
                tx.setStatus(from);

                assertThatThrownBy(() -> transitionService.transition(tx, to, 1L, "invalid"))
                        .isInstanceOf(InvalidTransitionException.class);
                assertThat(tx.getStatus()).isEqualTo(from);
            }
        }
    }
}
