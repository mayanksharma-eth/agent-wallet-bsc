# Initial npm release status — 2026-12-30

The owner explicitly authorized publishing the SDK. `mandate-fund-sdk@0.1.0` is
prepared for public release, but **is not published on npm yet**.

## Completed

- Removed the package's private flag; configured explicit public npm publication.
- Added MIT licensing, repository/homepage/issues metadata, ESM and TypeScript
  entry points, and a build hook so every packed archive contains compiled output.
- Restricted the published files to README, LICENSE, package metadata, compiled
  JavaScript and declarations. No runtime dependencies or install lifecycle hooks.
- Added a no-application-key guest quickstart using the actual deployed API.
- Verified source and example types, 11 offline SDK tests, and an isolated consumer
  installing the exact tarball. The two existing financial/backend integration
  tests remain explicitly opted in; they were not silently counted as offline passes.
- The installed tarball completed a real HTTPS guest-session policy rejection
  against `demo.mandate.fund`, with no wallet, funding, signature or transaction.
- `npm publish --dry-run --access public` passed. This does not publish a package
  and does not establish registry authorization.
- Added distribution checks to CI on Node 20, 22 and 24.

## Registry authorization

npm authentication completed successfully. The public install name selected for
the release is `mandate-fund-sdk`. It contains no maintainer name. Registry
publication and an independent registry-consumer verification are the remaining
release steps; a login alone does not establish successful publication.

## Other follow-ups

The deployed fork demo, public onboarding, policy isolation, signed wrap/swap,
receipt evidence, replay protection, wallet/quote APIs and a read-only AI chat
turn have already passed live checks. Backup and rollback artifacts are saved.

Automatic wallet funding, credential self-service, tenant order execution,
USD/daily limits and new wallet/protocol adapters are separate implementation
work. They are not enabled or advertised by this SDK packaging release.
