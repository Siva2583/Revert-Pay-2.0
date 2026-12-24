function LogoMark({ size = 40, decorative = false }) {
  return (
      <img
          className="logo-mark-image"
          src="/revertpay-logo.jpeg"
          width={size}
          height={size}
          alt={decorative ? "" : "RevertPay logo"}
          aria-hidden={decorative ? "true" : undefined}
      />
  );
}

function LogoMarkCompact({ size = 24, decorative = false }) {
  return <LogoMark size={size} decorative={decorative} />;
}

function Logo({
                size = 40,
                variant = "mark",
                withWordmark = false,
                light = false,
              }) {
  const Mark = variant === "compact" ? LogoMarkCompact : LogoMark;

  if (!withWordmark) {
    return <Mark size={size} />;
  }

  return (
      <div className="logo-lockup">
        <Mark size={size} decorative />
        <span
            className="logo-wordmark"
            style={{ color: light ? "#F5F5F0" : "#E9EDE9" }}
        >
        RevertPay
      </span>
      </div>
  );
}

export default Logo;
export { LogoMark, LogoMarkCompact };