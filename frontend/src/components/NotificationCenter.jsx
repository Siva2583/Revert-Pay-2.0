import { useCallback, useEffect, useRef, useState } from "react";
import API from "../services/api";
import { apiRequest } from "../services/request";
import { formatDate, formatStatus } from "../utils/formatters";
import Icon from "./Icon";

function isNotificationRead(notification) {
    if (typeof notification.read === "boolean") return notification.read;
    if (typeof notification.isRead === "boolean") return notification.isRead;
    return Boolean(notification.readAt);
}

function NotificationCenter({ token }) {
    const [open, setOpen] = useState(false);
    const [notifications, setNotifications] = useState([]);
    const [unreadCount, setUnreadCount] = useState(0);
    const [loading, setLoading] = useState(false);
    const [error, setError] = useState("");
    const [markingId, setMarkingId] = useState(null);
    const containerRef = useRef(null);
    const triggerRef = useRef(null);

    const refreshUnreadCount = useCallback(async (signal) => {
        try {
            const result = await apiRequest(API.notificationUnreadCount, {
                token,
                signal,
                fallbackMessage: "Could not load unread notification count.",
            });
            setUnreadCount(Number(result?.count || 0));
        } catch (requestError) {
            if (requestError.name !== "AbortError") {
                // Keep the bell usable even if only the count endpoint is unavailable.
                setUnreadCount(0);
            }
        }
    }, [token]);

    const loadNotifications = useCallback(async () => {
        const controller = new AbortController();
        setLoading(true);
        setError("");

        try {
            const result = await apiRequest(API.notifications, {
                token,
                signal: controller.signal,
                fallbackMessage: "Could not load notifications.",
            });
            const rows = Array.isArray(result) ? result : result?.content || [];
            setNotifications(rows);
            await refreshUnreadCount(controller.signal);
        } catch (requestError) {
            if (requestError.name !== "AbortError") {
                setError(requestError.message || "Could not load notifications.");
            }
        } finally {
            setLoading(false);
        }
    }, [refreshUnreadCount, token]);

    useEffect(() => {
        let active = true;
        const controller = new AbortController();

        queueMicrotask(() => {
            if (active) refreshUnreadCount(controller.signal);
        });

        const intervalId = window.setInterval(() => {
            refreshUnreadCount(controller.signal);
        }, 30_000);

        return () => {
            active = false;
            window.clearInterval(intervalId);
            controller.abort();
        };
    }, [refreshUnreadCount]);

    useEffect(() => {
        if (!open) return undefined;

        const closeOnOutsideClick = (event) => {
            if (!containerRef.current?.contains(event.target)) {
                setOpen(false);
            }
        };
        const closeOnEscape = (event) => {
            if (event.key === "Escape") {
                setOpen(false);
                triggerRef.current?.focus();
            }
        };

        document.addEventListener("pointerdown", closeOnOutsideClick);
        document.addEventListener("keydown", closeOnEscape);
        return () => {
            document.removeEventListener("pointerdown", closeOnOutsideClick);
            document.removeEventListener("keydown", closeOnEscape);
        };
    }, [open]);

    const togglePanel = () => {
        const nextOpen = !open;
        setOpen(nextOpen);
        if (nextOpen) loadNotifications();
    };

    const markAsRead = async (notification) => {
        const notificationId = notification.id;
        if (!notificationId || isNotificationRead(notification)) return;

        setMarkingId(notificationId);
        setError("");
        try {
            const updated = await apiRequest(API.notificationRead(notificationId), {
                token,
                method: "PATCH",
                fallbackMessage: "Could not mark this notification as read.",
            });
            setNotifications((current) => current.map((item) =>
                item.id === notificationId
                    ? { ...item, ...(updated || {}), read: true }
                    : item
            ));
            setUnreadCount((current) => Math.max(0, current - 1));
        } catch (requestError) {
            setError(requestError.message || "Could not mark this notification as read.");
        } finally {
            setMarkingId(null);
        }
    };

    return (
        <div className="notification-center" ref={containerRef}>
            <button
                ref={triggerRef}
                type="button"
                className="notification-trigger"
                onClick={togglePanel}
                aria-label={`Notifications${unreadCount ? `, ${unreadCount} unread` : ""}`}
                aria-expanded={open}
                aria-controls="notification-panel"
                title="Notifications"
            >
                <Icon name="bell" size={20} />
                {unreadCount > 0 && (
                    <span className="notification-count" aria-hidden="true">
            {unreadCount > 99 ? "99+" : unreadCount}
          </span>
                )}
            </button>

            {open && (
                <section
                    id="notification-panel"
                    className="notification-panel"
                    aria-label="Notifications"
                >
                    <div className="notification-panel-header">
                        <div>
                            <p className="eyebrow">Updates</p>
                            <h2>Notifications</h2>
                        </div>
                        <div className="notification-panel-actions">
              <span className="notification-unread-label">
                {unreadCount} unread
              </span>
                            <button
                                type="button"
                                className="notification-refresh"
                                onClick={loadNotifications}
                                disabled={loading}
                                aria-label="Refresh notifications"
                                title="Refresh"
                            >
                                <Icon name="refresh" size={17} />
                            </button>
                            <button
                                type="button"
                                className="notification-refresh"
                                onClick={() => setOpen(false)}
                                aria-label="Close notifications"
                                title="Close"
                            >
                                <Icon name="close" size={17} />
                            </button>
                        </div>
                    </div>

                    {error && (
                        <div className="notification-error" role="alert">
                            <span>{error}</span>
                            <button type="button" onClick={loadNotifications}>Retry</button>
                        </div>
                    )}

                    {loading && notifications.length === 0 ? (
                        <div className="notification-state" role="status">
                            <span className="notification-spinner" aria-hidden="true" />
                            Loading notifications…
                        </div>
                    ) : notifications.length === 0 ? (
                        <div className="notification-state notification-empty">
              <span className="notification-empty-icon">
                <Icon name="inbox" size={22} />
              </span>
                            <strong>You’re all caught up</strong>
                            <span>Escrow updates will appear here.</span>
                        </div>
                    ) : (
                        <div className="notification-list" aria-live="polite">
                            {notifications.map((notification) => {
                                const read = isNotificationRead(notification);
                                const transition = notification.toStatus
                                    ? `${formatStatus(notification.fromStatus)} → ${formatStatus(notification.toStatus)}`
                                    : formatStatus(notification.eventType);

                                return (
                                    <article
                                        className={`notification-item ${read ? "" : "notification-item-unread"}`.trim()}
                                        key={notification.id || `${notification.eventId}-${notification.recipientId}`}
                                    >
                    <span
                        className={`notification-item-mark ${read ? "notification-item-mark-read" : ""}`}
                        aria-hidden="true"
                    />
                                        <div className="notification-item-content">
                                            <div className="notification-item-topline">
                                                <strong>{notification.message || transition}</strong>
                                                <time dateTime={notification.createdAt || undefined}>
                                                    {formatDate(notification.createdAt)}
                                                </time>
                                            </div>
                                            <p>{transition}</p>
                                            <div className="notification-item-footer">
                                                <span>Escrow #{notification.escrowId ?? "—"}</span>
                                                {!read && (
                                                    <button
                                                        type="button"
                                                        onClick={() => markAsRead(notification)}
                                                        disabled={markingId === notification.id}
                                                    >
                                                        {markingId === notification.id ? "Saving…" : "Mark read"}
                                                    </button>
                                                )}
                                            </div>
                                        </div>
                                    </article>
                                );
                            })}
                        </div>
                    )}
                </section>
            )}
        </div>
    );
}

export default NotificationCenter;