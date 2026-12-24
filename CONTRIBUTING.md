# Contributing to SafeCircle

Thanks for taking the time to review SafeCircle. It is an experimental, unreleased safety app, so reliability and privacy matter more than adding features quickly.

## Before opening a change

- Read [README.md](README.md), the [architecture and security model](docs/ARCHITECTURE.md), and [known issues](docs/KNOWN-ISSUES.md).
- Check existing issues and discussions before starting substantial work.
- For large changes, open an issue first to discuss the approach.

## Development

- Use JDK 17 and the Android SDK.
- Run the unit tests with `./gradlew testDebugUnitTest`.
- Build a debug APK with `./gradlew assembleDebug`.
- Keep changes focused and include tests for safety-critical behavior where practical.

## Security and privacy

- Never commit API tokens, passwords, private keys, signing keys, production configuration, personal data, or real user location/message data.
- Use placeholders and synthetic data in examples and tests.
- Do not claim an alert-delivery or cryptographic guarantee unless the implementation and tests support it.
- Please do not publish details of a suspected exploitable vulnerability in a public issue. Follow [SECURITY.md](SECURITY.md).

## Pull requests

Please describe the problem, the change, how you tested it, and any impact on privacy, permissions, battery use, or alert delivery. State clearly when a change is untested or remains experimental.

By contributing, you agree that your contribution is submitted under the repository's applicable license. If no license is present, please discuss licensing with the maintainer before contributing substantial code.
