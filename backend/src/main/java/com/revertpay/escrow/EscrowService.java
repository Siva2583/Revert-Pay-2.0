package com.revertpay.escrow;

import com.revertpay.account.Account;
import com.revertpay.account.AccountRepository;
import com.revertpay.account.AccountService;
import com.revertpay.dto.EscrowInitiateRequest;
import com.revertpay.dto.EscrowInitiateResponse;
import com.revertpay.exception.IdempotencyConflictException;
import com.revertpay.exception.ResourceNotFoundException;
import com.revertpay.ledger.LedgerService;
import com.revertpay.security.JwtService;
import com.revertpay.user.Role;
import com.revertpay.user.User;
import com.revertpay.user.UserRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;


@Service
public class EscrowService {

    private final EscrowTransitionService transitionService;
    private final UserRepository userRepository;
    private final JwtService jwtService;
    private final EscrowRepository escrowRepository;
    private final AccountService accountService;
    private final AccountRepository accountRepository;
    private final LedgerService ledgerService;

    public EscrowService(
            EscrowTransitionService transitionService, EscrowRepository escrowRepository,
            UserRepository userRepository,
            JwtService jwtService,
            AccountService accountService,
            AccountRepository accountRepository,
            LedgerService ledgerService
    ) {
        this.transitionService = transitionService;
        this.escrowRepository = escrowRepository;
        this.userRepository = userRepository;
        this.jwtService = jwtService;
        this.accountService = accountService;
        this.accountRepository = accountRepository;
        this.ledgerService = ledgerService;
    }

    @Transactional
    public void autoReleaseEscrow(Long id) {

        EscrowTransaction transaction = escrowRepository.findByIdForUpdate(id)
                .orElseThrow(() -> ResourceNotFoundException.escrow(id));

        // Another request may already have released it.
        if (transaction.getStatus() != EscrowStatus.SHIPPED) {
            return;
        }

        // Recheck the deadline after acquiring the lock.
        if (transaction.getAutoReleaseAt() == null ||
                transaction.getAutoReleaseAt().isAfter(LocalDateTime.now())) {
            return;
        }

        Long sellerId = transaction.getSeller().getId();

        Account seller = accountRepository.findByAccountNumber("ACC" + sellerId)
                .orElseThrow(() -> ResourceNotFoundException.account("ACC" + sellerId));

        Account escrow = accountRepository.findByAccountNumber("ESCROW_HOLDING")
                .orElseThrow(() -> ResourceNotFoundException.account("ESCROW_HOLDING"));

        ledgerService.transfer(
                escrow,
                seller,
                transaction.getAmount(),
                transaction.getId()
        );

        transitionService.transition(
                transaction,
                EscrowStatus.RELEASED,
                null,
                "Automatic release after timeout"
        );

        escrowRepository.save(transaction);
    }

    @Transactional
    public EscrowInitiateResponse cancelTransaction(Long id, String token) {

        if (!jwtService.isTokenValid(token)) {
            throw new AccessDeniedException("Invalid or expired token");
        }

        EscrowTransaction transaction = escrowRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.escrow(id));

        Long buyerId = jwtService.extractUserId(token);

        if (!buyerId.equals(transaction.getBuyer().getId())) {
            throw new AccessDeniedException("Unauthorized: Not the transaction buyer");
        }

        if (transaction.getStatus() != EscrowStatus.PAYMENT_INITIATED) {
            throw new InvalidTransitionException(
                    "Transaction cannot be cancelled from status: "
                            + transaction.getStatus());
        }

        LocalDateTime deadline = transaction.getConfirmationDeadline();

        if (deadline == null || !LocalDateTime.now().isBefore(deadline)) {
            throw new InvalidTransitionException(
                    "Confirmation window expired. Transaction cannot be cancelled.");
        }

        transitionService.transition(
                transaction,
                EscrowStatus.CANCELLED,
                buyerId,
                "Buyer declined transaction"
        );

        EscrowTransaction savedTransaction =
                escrowRepository.save(transaction);

        return buildInitiateResponse(savedTransaction);
    }

    private String generateRequestHash(EscrowInitiateRequest req) {
        try {
            String payload = req.getSellerAccountNumber() + "|" +
                    req.getAmount().stripTrailingZeros().toPlainString() + "|" +
                    req.getItemName();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);

        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed by the JLS; reaching this means the JVM is broken.
            throw new IllegalStateException("Unable to request hash ", e);
        }
    }

    @Transactional
    public EscrowInitiateResponse confirmTransaction(Long id, String token) {

        if (!jwtService.isTokenValid(token)) {
            throw new AccessDeniedException("Invalid or expired token");
        }

        EscrowTransaction transaction = escrowRepository.findByIdForUpdate(id)
                .orElseThrow(() -> ResourceNotFoundException.escrow(id));

        Long buyerId = jwtService.extractUserId(token);

        if (!buyerId.equals(transaction.getBuyer().getId())) {
            throw new AccessDeniedException("Unauthorized: Not the transaction buyer");
        }

        // Confirmation is allowed only during the pending stage.
        if (transaction.getStatus() != EscrowStatus.PAYMENT_INITIATED) {
            throw new InvalidTransitionException(
                    "Transaction cannot be confirmed from status: "
                            + transaction.getStatus());
        }

        // Reject confirmation after the 40-second deadline.
        LocalDateTime deadline = transaction.getConfirmationDeadline();

        if (deadline == null || !LocalDateTime.now().isBefore(deadline)) {
            throw new InvalidTransitionException(
                    "Confirmation window expired. Transaction cannot be confirmed.");
        }

        transitionService.transition(
                transaction,
                EscrowStatus.CREATED,
                buyerId,
                "Buyer confirmed transaction"
        );

        EscrowTransaction savedTransaction =
                escrowRepository.save(transaction);

        return buildInitiateResponse(savedTransaction);
    }

    @PreAuthorize("hasRole('ADMIN')")
    public List<EscrowTransaction> getAdminDisputes() {
        return escrowRepository.findByStatus(EscrowStatus.UNDER_REVIEW);
    }

    private EscrowInitiateResponse buildInitiateResponse(
            EscrowTransaction transaction
    ) {
        EscrowInitiateResponse response = new EscrowInitiateResponse();

        response.setEscrowid(transaction.getId());
        response.setSellername(transaction.getSeller().getName());
        response.setItemName(transaction.getItemName());
        response.setAmount(transaction.getAmount());
        response.setStatus(transaction.getStatus());

        return response;
    }

    public EscrowInitiateResponse transactionRequest(
            EscrowInitiateRequest req,
            String token,
            String idempotencyKey
    ) {
        String requestHash = generateRequestHash(req);

        Optional<EscrowTransaction> existing =
                escrowRepository.findByIdempotencyKey(idempotencyKey);

        if (existing.isPresent()) {
            EscrowTransaction previous = existing.get();
            if (!previous.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException(
                        "Idempotency key reused with different request data");
            }

            return buildInitiateResponse(previous);
        }

        Account sellerAccount = accountService
                .findByAccountNumber(req.getSellerAccountNumber())
                .orElseThrow(() -> ResourceNotFoundException.account(
                        req.getSellerAccountNumber()));

        Long sellerId = sellerAccount.getOwnerId();

        BigDecimal amount = req.getAmount();
        String itemName = req.getItemName();

        if (amount == null || amount.signum() <= 0) {
            // Normally unreachable: @Valid on the controller rejects this first.
            throw new IllegalArgumentException("Amount must be greater than zero");
        }

        if (!jwtService.isTokenValid(token)) {
            throw new AccessDeniedException("Invalid or expired token");
        }

        Long buyerId = jwtService.extractUserId(token);

        User buyer = userRepository.findById(buyerId)
                .orElseThrow(() -> ResourceNotFoundException
                        .account("buyer:" + buyerId));

        User seller = userRepository.findById(sellerId)
                .orElseThrow(() -> ResourceNotFoundException
                        .account("seller:" + sellerId));

        if (seller.getRole() != Role.SELLER) {
            throw new IllegalArgumentException("Selected user is not a seller");
        }

        if (buyerId.equals(sellerId)) {
            throw new IllegalArgumentException("Buyer cannot be the seller");
        }

        if (buyer.getRole() != Role.BUYER) {
            throw new AccessDeniedException("Only buyers can initiate escrow");
        }

        EscrowTransaction escrowTransaction = new EscrowTransaction();
        escrowTransaction.setBuyer(buyer);
        escrowTransaction.setSeller(seller);
        escrowTransaction.setItemName(itemName);
        escrowTransaction.setAmount(amount);
        escrowTransaction.setStatus(EscrowStatus.PAYMENT_INITIATED);
        escrowTransaction.setIdempotencyKey(idempotencyKey);
        escrowTransaction.setRequestHash(requestHash);

        LocalDateTime now = LocalDateTime.now();
        escrowTransaction.setCreatedAt(now);
        escrowTransaction.setConfirmationDeadline(now.plusSeconds(40));

        EscrowTransaction savedEscrow = escrowRepository.save(escrowTransaction);

        return buildInitiateResponse(savedEscrow);
    }

    @Transactional
    public String checkExpiry(Long id) {
        EscrowTransaction transaction = escrowRepository.findByIdForUpdate(id)
                .orElseThrow(() -> ResourceNotFoundException.escrow(id));

        if (transaction.getStatus() != EscrowStatus.PAYMENT_INITIATED) {
            return "Not pending confirmation";
        }

        LocalDateTime deadline = transaction.getConfirmationDeadline();

        if (deadline != null && !LocalDateTime.now().isBefore(deadline)) {
            transitionService.transition(
                    transaction,
                    EscrowStatus.EXPIRED,
                    null,
                    "Confirmation window expired"
            );

            escrowRepository.save(transaction);
            return "Expired";
        }

        return "Still within confirmation window";
    }

    @Transactional
    public EscrowInitiateResponse fundTransaction(Long id, String token) {

        if (!jwtService.isTokenValid(token)) {
            throw new AccessDeniedException("Invalid or expired token");
        }

        EscrowTransaction transaction = escrowRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.escrow(id));

        Long buyerId = jwtService.extractUserId(token);

        if (!buyerId.equals(transaction.getBuyer().getId())) {
            throw new AccessDeniedException("Unauthorized: Not the transaction buyer");
        }

        // Funding is permitted ONLY after successful confirmation.
        if (transaction.getStatus() != EscrowStatus.CREATED) {
            throw new InvalidTransitionException(
                    "Payment rejected. Transaction must be confirmed first.");
        }

        Account buyer = accountRepository
                .findByAccountNumber("ACC" + buyerId)
                .orElseThrow(() -> ResourceNotFoundException.account("ACC" + buyerId));

        Account escrowAccount = accountRepository
                .findByAccountNumber("ESCROW_HOLDING")
                .orElseThrow(() -> ResourceNotFoundException.account("ESCROW_HOLDING"));

        BigDecimal amount = transaction.getAmount();

        // Transfer money only after all validation passes.
        ledgerService.transfer(
                buyer,
                escrowAccount,
                amount,
                transaction.getId()
        );

        transitionService.transition(transaction, EscrowStatus.FUNDED, buyerId,
                "Escrow funded successfully");

        EscrowTransaction savedTransaction =
                escrowRepository.save(transaction);

        return buildInitiateResponse(savedTransaction);
    }

    @Transactional
    public void shipTransaction(Long id, String token) {
        if (!jwtService.isTokenValid(token)) {
            throw new AccessDeniedException("Invalid or expired token");
        }

        Long sellerId = jwtService.extractUserId(token);

        EscrowTransaction transaction = escrowRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.escrow(id));

        Long escrowSellerId = transaction.getSeller().getId();

        if (!sellerId.equals(escrowSellerId)) {
            throw new AccessDeniedException("Only the seller can ship this escrow");
        }

        transitionService.transition(transaction, EscrowStatus.SHIPPED, sellerId,
                "Shipment Done Successfully!!");

        LocalDateTime present = LocalDateTime.now();
        transaction.setShippedAt(present);
        transaction.setAutoReleaseAt(present.plusMinutes(5));
        escrowRepository.save(transaction);
    }

    public List<EscrowTransaction> getTransactions(String token, String role) {
        if (!jwtService.isTokenValid(token)) {
            throw new AccessDeniedException("Invalid or expired token");
        }

        Long id = jwtService.extractUserId(token);

        if ("seller".equals(role)) {
            return escrowRepository.findBySellerId(id);
        }

        return escrowRepository.findByBuyerId(id);
    }

    @Transactional
    public void confirmEscrow(Long id, String token) {

        if (!jwtService.isTokenValid(token)) {
            throw new AccessDeniedException("Invalid or expired token");
        }

        Long tokenId = jwtService.extractUserId(token);

        EscrowTransaction transaction = escrowRepository.findByIdForUpdate(id)
                .orElseThrow(() -> ResourceNotFoundException.escrow(id));

        Long buyerId = transaction.getBuyer().getId();
        Long sellerId = transaction.getSeller().getId();

        Account seller = accountRepository.findByAccountNumber("ACC" + sellerId)
                .orElseThrow(() -> ResourceNotFoundException.account("ACC" + sellerId));

        if (!buyerId.equals(tokenId)) {
            throw new AccessDeniedException("Unauthorized: Not the transaction buyer");
        }

        if (transaction.getStatus() != EscrowStatus.SHIPPED) {
            throw new InvalidTransitionException(
                    "Escrow cannot be released from status: " + transaction.getStatus());
        }

        Account escrow = accountRepository.findByAccountNumber("ESCROW_HOLDING")
                .orElseThrow(() -> ResourceNotFoundException.account("ESCROW_HOLDING"));

        ledgerService.transfer(escrow, seller, transaction.getAmount(), transaction.getId());
        transitionService.transition(transaction, EscrowStatus.RELEASED, tokenId,
                "Funds Released Successfully!");
        escrowRepository.save(transaction);
    }
}