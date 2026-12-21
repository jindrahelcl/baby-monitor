# Public repository

The source is public. The deployment and every monitoring session are private.

- Use placeholders such as `monitor.example.com` in docs, examples and tests. Keep real hostnames, IP addresses, device identifiers, household details and private project links out of commits, issues and build logs.
- Keep deployment configuration outside the tracked tree. Never publish signing keys, credentials, pairing codes, session tokens or device trust records. Treat anything embedded in the APK or served to a browser as public.
- Use synthetic audio, video and device data for fixtures. Report sanitized test results only. Keep real screenshots, QR codes, recordings, network traces and raw logs private.
- Assume a stranger knows the protocol and can run a modified client. Enforce pairing, authorization and local-only session start independently of the subscriber UI.
- Before publishing, review the staged diff, filenames and commit message for sensitive data. Check any release artifacts separately.
