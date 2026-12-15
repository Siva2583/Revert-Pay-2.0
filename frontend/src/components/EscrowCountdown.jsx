// frontend/src/components/EscrowCountdown.jsx
import useCountdown from "../hooks/useCountdown";

export default function EscrowCountdown({
                                            deadline,
                                            label = "Time left",
                                            expiredLabel = "Expired",
                                        }) {
    const { label: timeLabel, expired } = useCountdown(deadline);

    if (!timeLabel) return null;

    return (
        <>
            <span>{expired ? expiredLabel : label}</span>
            <strong>{expired ? "00:00" : timeLabel}</strong>
        </>
    );
}