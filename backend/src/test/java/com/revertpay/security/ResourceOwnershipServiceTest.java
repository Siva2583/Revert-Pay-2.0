package com.revertpay.security;

import com.revertpay.dispute.Dispute;
import com.revertpay.dispute.DisputeRepository;
import com.revertpay.escrow.EscrowRepository;
import com.revertpay.escrow.EscrowTransaction;
import com.revertpay.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ResourceOwnershipServiceTest {

    @Mock
    private EscrowRepository escrowRepository;

    @Mock
    private DisputeRepository disputeRepository;

    private ResourceOwnershipService ownershipService;

    private User buyer;
    private User seller;
    private User stranger;
    private EscrowTransaction escrow;
    private Dispute dispute;

    @BeforeEach
    void setUp() {
        ownershipService = new ResourceOwnershipService(escrowRepository, disputeRepository);
        buyer = new User();
        buyer.setId(1L);
        seller = new User();
        seller.setId(2L);
        stranger = new User();
        stranger.setId(3L);

        escrow = new EscrowTransaction();
        escrow.setId(10L);
        escrow.setBuyer(buyer);
        escrow.setSeller(seller);

        dispute = new Dispute();
        dispute.setId(20L);
        dispute.setTransaction(escrow);
    }

    private Authentication authFor(User user) {
        return new UsernamePasswordAuthenticationToken(user, null, List.of());
    }

    @Test
    void isBuyerReturnsTrueOnlyForBuyer() {
        when(escrowRepository.findById(10L)).thenReturn(Optional.of(escrow));

        assertThat(ownershipService.isBuyer(10L, authFor(buyer))).isTrue();
        assertThat(ownershipService.isBuyer(10L, authFor(seller))).isFalse();
        assertThat(ownershipService.isBuyer(10L, authFor(stranger))).isFalse();
        assertThat(ownershipService.isBuyer(10L, null)).isFalse();
    }

    @Test
    void isSellerReturnsTrueOnlyForSeller() {
        when(escrowRepository.findById(10L)).thenReturn(Optional.of(escrow));

        assertThat(ownershipService.isSeller(10L, authFor(seller))).isTrue();
        assertThat(ownershipService.isSeller(10L, authFor(buyer))).isFalse();
        assertThat(ownershipService.isSeller(10L, authFor(stranger))).isFalse();
        assertThat(ownershipService.isSeller(10L, null)).isFalse();
    }

    @Test
    void canAccessDisputeAllowsBuyerAndSellerOnly() {
        when(disputeRepository.findById(20L)).thenReturn(Optional.of(dispute));

        assertThat(ownershipService.canAccessDispute(20L, authFor(buyer))).isTrue();
        assertThat(ownershipService.canAccessDispute(20L, authFor(seller))).isTrue();
        assertThat(ownershipService.canAccessDispute(20L, authFor(stranger))).isFalse();
        assertThat(ownershipService.canAccessDispute(20L, null)).isFalse();
    }
}
