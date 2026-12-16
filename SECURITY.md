# Security policy

## Supported versions
Only the latest release receives fixes.

## Reporting a vulnerability
Please **do not open a public issue**. Use GitHub's private vulnerability reporting
("Security" tab → "Report a vulnerability") with steps to reproduce and the impact you see.
You will get an answer within 7 days; a fix or mitigation follows as fast as the severity requires.

## Scope worth knowing
- The companion server authenticates every API and MCP call with one bearer token. Treat the pairing QR code
  like a password; regenerate the token (delete `token` in the data folder) if it leaks.
- The server is meant for a home network or a VPN. Put it behind HTTPS (a reverse proxy) before exposing it
  to the internet.
- The app allows plain HTTP because self-hosted servers often use it inside a private network.
