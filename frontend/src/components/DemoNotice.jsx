import "../styles/demo-notice.css";

function DemoNotice({ variant = "auth" }) {
    return (
        <aside
            className={`demo-notice demo-notice--${variant}`}
            role="note"
            aria-label="Demo environment notice"
        >
            <strong>Public demo only.</strong> Balances and escrow activity are simulated;
            no real money moves. Do not enter real financial or sensitive personal information.
        </aside>
    );
}

export default DemoNotice;