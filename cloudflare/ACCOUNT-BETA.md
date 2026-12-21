# TapPilot account beta

This development build supports one active phone per Cloud account. Replacing a phone clears all previous AI grants. Self-hosted pairing uses the configured HTTPS relay directly. Preview mode requires no Cloud account.

## Before live use

Use an isolated Worker and a new DEVICES binding on tappilot-cloud.rakibislam.com. Leave existing relays and the website untouched. Disable alternate public hostnames for this new deployment. Run npm ci and npm test in cloudflare first.

Protect /account and /account/* with the same Cloudflare Access application, restricted to invited addresses, with email OTP or a configured Google provider. Do not put browser login in front of /app/status, /app/exchange or the MCP routes. Set ACCESS_ISSUER to the HTTPS team origin without a trailing slash and ACCESS_AUD to the application audience. Set BETA_EMAILS as a comma-separated secret and ACCOUNT_SECRET as a separate high entropy random secret of at least 32 bytes. Keep it stable or users will lose their existing account mapping. Configure request limits before inviting testers. Keep request URLs and tokens out of logs.

Status reports configuration presence only. Check the real Access policy, callback, denial, expiration and revocation with two test accounts before distribution. Do not enable a paid plan. The account page shows relay usage, sign out and relay deletion. Deletion does not remove a Google or Access identity. Sign out of the browser separately when using shared devices.

## Android test

Use a separate beta application ID. Start on Android 11 or newer. Verify offline preview, Back, rotation, browser return within two minutes, starting in Off, and removal of the previous phone. Confirm a self-hosted session never contacts the Cloud hostname. No APK publication is required.
