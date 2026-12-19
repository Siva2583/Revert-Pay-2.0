// frontend/src/hooks/useCountdown.js
import { useEffect, useMemo, useState } from "react";

export default function useCountdown(deadline) {
    const targetMs = useMemo(() => {
        if (!deadline) return null;
        // Java LocalDateTime can serialize with 6–9 fractional digits; JS Date accepts 3.
        const normalized = String(deadline).replace(/(\.\d{3})\d+/, "$1");
        const parsed = new Date(normalized).getTime();
        return Number.isNaN(parsed) ? null : parsed;
    }, [deadline]);

    const [now, setNow] = useState(() => Date.now());

    useEffect(() => {
        if (targetMs === null) return undefined;
        const syncId = setTimeout(() => setNow(Date.now()), 0);
        if (targetMs <= Date.now()) return () => clearTimeout(syncId);
        const id = setInterval(() => setNow(Date.now()), 1000);
        return () => {
            clearTimeout(syncId);
            clearInterval(id);
        };
    }, [targetMs]);

    if (targetMs === null) {
        return { label: null, seconds: null, expired: false };
    }

    const remainingMs = Math.max(0, targetMs - now);
    const totalSeconds = Math.ceil(remainingMs / 1000);

    return {
        label: `${String(Math.floor(totalSeconds / 60)).padStart(2, "0")}:${String(totalSeconds % 60).padStart(2, "0")}`,
        seconds: totalSeconds,
        expired: remainingMs <= 0,
    };
}