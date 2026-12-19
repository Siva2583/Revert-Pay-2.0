package com.revertpay.notification;

import com.revertpay.escrow.EscrowStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(
        name = "notifications",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_notification_event_recipient",
                columnNames = {"event_id", "recipient_id"}
        )
)
@Getter
@Setter
@NoArgsConstructor
public class Notification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, updatable = false)
    private UUID eventId;

    @Column(name = "recipient_id", nullable = false, updatable = false)
    private Long recipientId;

    private Long actorId;

    @Column(name = "escrow_id", nullable = false, updatable = false)
    private Long escrowId;

    @Column(nullable = false, length = 80)
    private String eventType;

    @Enumerated(EnumType.STRING)
    private EscrowStatus fromStatus;

    @Enumerated(EnumType.STRING)
    private EscrowStatus toStatus;

    @Column(nullable = false, length = 300)
    private String message;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    private Instant readAt;
}