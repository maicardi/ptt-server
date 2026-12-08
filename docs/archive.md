# Walkie Talkie Server 2.2.0 — Archive (preview)

The archive is an independent, opt-in feature of the multi-tenant server. Existing Android and desktop clients keep their existing API and audio wire protocol. Recording is not retroactive. Before enabling it, inform every user, including new users, and ensure the processing, retention and access are authorized. Do not enable it for covert recording.

## Activation and storage

The archive is off by default. Both opt-in variables are required. The server exposes a public minimal recording status at GET /archive/recording-status; no archived metadata or audio is public.

    PTT_ARCHIVE_ENABLED=true
    PTT_ARCHIVE_USERS_INFORMED=true
    PTT_ARCHIVE_DATA_DIR=/app/archive
    PTT_ARCHIVE_MAX_SIZE_GB=50
    PTT_ARCHIVE_MIN_FREE_GB=2

Use a dedicated persistent Docker volume mounted at /app/archive. Verify and preserve the existing tenant data mount separately before replacing the container. Never share the same archive volume between concurrent server processes. Keep backups private and encrypted at rest where possible, and restrict host/volume access. The archive is not retroactive; no automatic deletion or time-based retention is configured. The 50 decimal GB cap is on audio (metadata, SQLite/WAL, and backups require additional space). If quota, free space, writer capacity, or storage fails, live audio continues; the administrative dashboard reports errors and affected recordings may be partial or missing. A quota or disk error does not evict old recordings. Review health and storage, and delete or expand storage if needed.

SQLite archive.db and audio files are in the same dedicated volume. The archive does not replace tenants.json. Back up the entire archive volume while the server is stopped (or use an explicitly consistent SQLite/file backup procedure). Restore the archive and tenant data separately; retain the old image/container until deployment is verified.

## Console

Open https://your-server/archive over HTTPS. On first authorization, supply the existing Super Admin bootstrap token and persisted Super Admin PIN. Later logins in the same trusted browser need the PIN only; the bootstrap token is not stored in the browser. The browser receives a random revocable Secure/HttpOnly/SameSite cookie. Cookies expire or can be cleared; the trusted cookie is renewed after login. The web session expires after one hour of inactivity; automatic search polling does not extend it. Browser enrollment is persistent, web sessions are not. Up to 100 trusted browsers; revocation blocks subsequent requests; a response already being streamed cannot be recalled. The web session does not invalidate the desktop administration session. Keep the token and PIN private. Use HTTPS through a trusted proxy; HTTP login will not persist secure cookies.

The UI supports metadata search, tenant/channel/sender/presence/date/duration filters, pagination, sorting, playback, sequential playback of selected items on the current page, audio download, CSV (10,000 rows), ZIP (100 files, 250 MB), individual/multiple deletion, browser revocation/rename and audit of administrative operations. It does not transcribe speech. Presence indicates devices connected during the talk burst, not proof of receipt or listening. Multiple connections of the same device are recorded as separate intervals. The audio duration measures received samples, not wall-clock PTT time. Date/time is stored as epoch milliseconds and displayed in the browser's local time zone. Deleted tenants' recordings are retained until explicitly removed. No client update is required; external prior user information is required before activation.

PCM is saved as WAV, Opus as Ogg/Opus without re-encoding. A browser without Opus support can download the file and use a compatible player. Audio capture is performed after the existing floor and payload checks, independently of peer fan-out. Bounded async writers isolate disk I/O from the relay. Empty bursts are not kept. A crash may lose buffered packets and incomplete presence information; the server attempts to repair files with partial status on the next startup. Do not treat the archive as a guaranteed complete legal or emergency record.

## Verification before production

Run the server CI including test suite and Docker build; validate browser HTTPS login/restart/revocation, PCM and Opus playback on Android/Linux browsers, concurrent channels, Multi-RX presence, abrupt disconnection/restart, quota and disk errors, deletion/backup/restore, and compatibility with installed clients 2.1.1. Existing clients are not automatically updated. Do not deploy until the existing tenant storage mount is verified and user information is complete.
