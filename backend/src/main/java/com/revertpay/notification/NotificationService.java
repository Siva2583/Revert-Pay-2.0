package com.revertpay.notification;

import com.revertpay.dto.NotificationResponse;
import com.revertpay.escrow.EscrowStatus;
import com.revertpay.kafka.EscrowEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class NotificationService {

    private final NotificationRepository notificationRepository;
    @Transactional
    public void createForEvent(EscrowEvent event) {
        if (event.eventId() == null || event.escrowId() == null) {
            throw new IllegalArgumentException("Notification event requires eventId and escrowId");
        }

        Set<Long> recipients = new LinkedHashSet<>();
        if (event.buyerId() != null) {
            recipients.add(event.buyerId());
        }
        if (event.sellerId() != null) {
            recipients.add(event.sellerId());
        }
        if (event.actorId() != null) {
            recipients.remove(event.actorId());
        }

        EscrowStatus toStatus = event.toStatus() != null
                ? event.toStatus()
                : statusFromEventType(event.eventType());
        String message = messageFor(toStatus, event.eventType());
        Instant createdAt = event.occurredAt() != null ? event.occurredAt() : Instant.now();

        List<Notification> notifications = new ArrayList<>();
        for (Long recipientId : recipients) {
            Notification notification = new Notification();
            notification.setEventId(event.eventId());
            notification.setRecipientId(recipientId);
            notification.setActorId(event.actorId());
            notification.setEscrowId(event.escrowId());
            notification.setEventType(event.eventType());
            notification.setFromStatus(event.fromStatus());
            notification.setToStatus(toStatus);
            notification.setMessage(message);
            notification.setCreatedAt(createdAt);
            notifications.add(notification);
        }

        if (!notifications.isEmpty()) {
            notificationRepository.saveAll(notifications);
        }
    }

    @Transactional(readOnly = true)
    public List<NotificationResponse> listForRecipient(Long recipientId) {
        return notificationRepository.findAllByRecipientIdOrderByCreatedAtDesc(recipientId)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public long unreadCount(Long recipientId) {
        return notificationRepository.countByRecipientIdAndReadAtIsNull(recipientId);
    }

    @Transactional
    public NotificationResponse markAsRead(Long notificationId, Long recipientId) {
        Notification notification = notificationRepository
                .findByIdAndRecipientId(notificationId, recipientId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Notification not found"));

        if (notification.getReadAt() == null) {
            notification.setReadAt(Instant.now());
            notification = notificationRepository.save(notification);
        }

        return toResponse(notification);
    }

    private NotificationResponse toResponse(Notification notification) {
        return new NotificationResponse(
                notification.getId(),
                notification.getEscrowId(),
                notification.getEventType(),
                notification.getFromStatus(),
                notification.getToStatus(),
                notification.getMessage(),
                notification.getCreatedAt(),
                notification.getReadAt(),
                notification.getReadAt() != null
        );
    }

    private EscrowStatus statusFromEventType(String eventType) {
        if (eventType == null || !eventType.startsWith("ESCROW_")) {
            return null;
        }
        try {
            return EscrowStatus.valueOf(eventType.substring("ESCROW_".length()));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private String messageFor(EscrowStatus status, String eventType) {
        if (status == null) {
            return "There is an update to your escrow.";
        }
        return switch (status) {
            case PAYMENT_INITIATED -> "A new escrow request was initiated.";
            case CREATED -> "The escrow was confirmed and is ready for funding.";
            case FUNDED -> "The escrow has been funded.";
            case SHIPPED -> "The seller marked the item as shipped.";
            case UNDER_REVIEW -> "The escrow is under dispute review.";
            case RELEASED -> "The escrow funds have been released.";
            case REFUNDED -> "The escrow funds have been refunded.";
            case CANCELLED -> "The escrow was cancelled.";
            case EXPIRED -> "The escrow confirmation window expired.";
        };
    }
}