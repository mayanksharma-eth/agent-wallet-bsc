# Initial npm release status — 2026-12-30

The owner explicitly authorized publishing the SDK. `@mandate/sdk@0.1.0` is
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

## Exact remaining blocker

`npm whoami --registry=https://registry.npmjs.org/` returns `ENEEDAUTH`. This
machine has no npm login configuration or publishing token. The package's public
registry lookup returns 404; scope ownership cannot be inferred from that result.
The publishing account/organization and permission to use `@mandate` must be
verified. No alternative package name or organization is created without the
owner choosing it.

Complete npm login locally, including npm's browser/second-factor prompts. Do not
paste tokens or passwords into chat. Then follow [sdk/RELEASING.md](../../sdk/RELEASING.md)
to publish the tested tarball, independently install the registry version, and
only then update public availability labels and publish the GitHub release.

## Other follow-ups

The deployed fork demo, public onboarding, policy isolation, signed wrap/swap,
receipt evidence, replay protection, wallet/quote APIs and a read-only AI chat
turn have already passed live checks. Backup and rollback artifacts are saved.

Automatic wallet funding, credential self-service, tenant order execution,
USD/daily limits and new wallet/protocol adapters are separate implementation
work. They are not enabled or advertised by this SDK packaging release.
