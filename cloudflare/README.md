# TapPilot Cloud Connect — private beta

A separate Cloudflare Workers + SQLite-backed Durable Objects implementation of the existing Android WebSocket and Streamable HTTP MCP relay. It is **not yet production-ready or published**. The current Python relay and URL remain unchanged. No paid resources, database migrations on existing services, custom domain, or public signup are needed for development.

## Design and boundaries

- One isolated Durable Object per randomly generated, 256-bit device route. No shared in-memory phone hub across users.
- Admin-only invitation endpoint. Each 10-minute six-digit code is single-use, with five attempts per invitation. A new invitation is needed after unpairing.
- Per-device state is stored in SQLite-backed DO key-value storage, rather than adding a separate D1 dependency in this beta.
- Phone WebSocket uses Hibernation, authenticated by a hashed device token. No persistent queue; one command at a time, bounded timeout and cancellation.
- OAuth authorization code + S256 PKCE, current-phone approval, expiring access and rotating refresh tokens, plus explicit bearer keys. Dynamic registration supports public clients with HTTPS redirects; CIMD, confidential clients, legacy SSE and batch JSON-RPC are not implemented here.
- Stored records include hashed tokens, client metadata, pairing state and usage counters. Code does not persist command bodies, screenshots or screen text. Cloudflare infrastructure and AI clients still process the data.
- 300 tool calls per device/day during beta, in addition to Cloudflare-wide free quotas. All invitations are admin-created. This is not an unlimited free public service.
- The worker has no public signup and does not provision paid services. DCR registration is capped at 20 clients per device; the beta is deliberately small.
- Existing Android protocol remains compatible. The revised Android build is required for safety fixes; do not use the new service with an old APK.

## Before deploying

Review these files and run tests:

    cd cloudflare
    npm test

Node tests use an in-memory mock Durable Object store and socket. They do not prove Cloudflare runtime behavior. Use Wrangler to run local integration tests, then a separate test Worker and a test Android phone with no private information. Confirm ChatGPT/Claude OAuth, reconnect, revocation, cancellation, concurrent device isolation and screenshots before production.

Install the official Cloudflare Wrangler tool using your preferred package manager. Run Wrangler login in **your own account**, select the intended free-plan account, and check its quotas. Create a **random secret of at least 32 characters** using a password manager. Put it in the worker's encrypted secret store as BETA_ADMIN_SECRET, never in wrangler.jsonc, source control, a frontend, or public messages.

Do not launch a public beta or add billing without owner approval. For an authorized free test deployment, from cloudflare/:

    npx wrangler login
    npx wrangler secret put BETA_ADMIN_SECRET
    npx wrangler deploy

Check the Worker name, account and whether SQLite-backed DO migrations are free in your account before confirming deployment. No deployed URL has been assumed in the Android app.

## Create a private invitation

After authorization and deployment, use a terminal with the secret in an environment variable (never send it to another person):

    curl -sS -X POST "$TAPPILOT_TEST_ORIGIN/admin/invites" \
      -H "Authorization: Bearer $TAPPILOT_BETA_ADMIN_SECRET"

The response includes a private relay URL, six-digit code and expiry. Use the full relay URL and code in the revised app's Pair this phone screen. Do not post the private invitation or access tokens in issues, messages or screenshots.

The phone must visibly approve each OAuth client. Start in View only. Verify Stop and revocation before enabling Control on a non-sensitive test environment.

## Website

The static website is in ../website. It can be deployed separately with Cloudflare Pages on the Free plan; use website as the output directory and no build command. It labels the connected cloud service and v1.5.1 as development, and links the existing official release list without publishing a new APK.

## Release gates

- Run the existing Python relay end-to-end suite and the new regression tests.
- Build and install the revised Android APK on Android 11+ and inspect behavior on physical devices.
- Run real Cloudflare environment and supported MCP-client integration tests. Mock tests are not a substitute.
- Load test against the free plan; monitor request, CPU, storage and DO active duration. Set beta admission limits and abuse protections before increasing invitations.
- Audit repository history, signing setup and any secrets. Select an open-source license with the owner. Confirm privacy policy and release notes.
- Only with owner authorization: merge, publish the APK, publish the website and open registration.

## Cloudflare dashboard build settings

For the separate `tappilot-beta` Worker, connect only this repository, set the production branch to `development/cloudflare-beta`, set the root directory to `cloudflare`, use `npx wrangler deploy` as the deploy command, and disable preview builds. The main branch and current VPS remain unchanged. The Worker must remain invite-only; do not publish an APK, website, or open signup during this test.
