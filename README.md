# TapPilot

Android-to-MCP bridge for owner-authorized AI assistance. Pair a device with a relay, explicitly approve AI connections, select an access mode, and stop or revoke access on the phone.

## Status

The public release is v1.5.0. Development branch v1.5.1 contains security fixes, a private Cloudflare beta implementation and static website source. Do **not** deploy the beta publicly or use it with sensitive data until the release gates pass. Existing self-hosted users may continue to use the Python relay; its deployment is not changed by this branch.

- [Android app](android/)
- [Python relay setup](relay/INSTALL.md)
- [Cloudflare beta guide](cloudflare/README.md)
- [Website preview source](website/index.html)
- [Bangla guide (earlier version)](README-bn.md)

## Development checks

Run `python -m unittest -v test_security_regressions` from relay/ and `npm test` from cloudflare/. The Development checks workflow compiles the debug APK and runs relay tests without deploying or publishing anything. Physical device and actual cloud integration tests are still required.

Use only devices you own or are expressly authorized to operate. Review the on-phone permissions and never share tokens or private invitation URLs. No new release, paid infrastructure, or license is authorized by this branch.
