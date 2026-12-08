# Multi-tenant preview (development branch, NOT production-ready)

Mode is opt-in via PTT_MULTITENANT_ENABLED=true. Leave it false on the production server.
When enabled, the server installs only /api/v3 routes and /health; the old shared-token
HTTP and WebSocket routes do not exist. Keep TLS mandatory at the reverse proxy; no
credential may appear in URLs, access logs or public health responses.

- Stable tenant IDs (family, or UUID); maximum four, channels 1..20 each.
- Separate ChannelRegistry and ChannelDirectory per tenant, persisted under PTT_TENANT_DATA_DIR.
- The bootstrap super administrator requires a NEW independently generated 32-byte hex token
  (PTT_SUPER_ADMIN_TOKEN) and six-digit PTT_ADMIN_PASSWORD. Do not reuse the old relay token.
- Device and invite tokens are 256-bit random URL-safe strings, persisted only as SHA-256 hashes.
- Activation consumes one invite atomically; expires after 24h. New devices activate with name and invite only. An authorized administrator or delegated inviter can enroll a six-digit server-side PIN later via POST /api/v3/admin/pin; GET returns configured status. Existing PIN verifiers are preserved; enrollment cannot overwrite an existing PIN. Legacy clients may still supply a PIN at activation.
- An existing device can redeem a second invitation with its own X-PTT-Token, retaining its identity.
- Elevated administration requires the device token AND a short-lived X-PTT-Admin-Session.
  POST /api/v3/admin/session with {"pin":"......"} obtains one, DELETE ends it.
  The client must discard and revoke elevation on entering child mode, and never cache the PIN.
  Local child mode is not remote attestation; knowing both credentials can authenticate as an adult.
- Super admin UI is desktop-only by design; server security depends on credentials, not platform headers.
- Channel PINs are independent of tenant membership. Membership is checked before every catalog,
  presence or WebSocket admission, and revocation removes live sockets before returning.
- Super-only operations under /api/v3/super/tenants; tenant admin endpoints under
  /api/v3/tenants/{tenantId}. Invites are ordinary member only except when issued by super admin.
- GET /api/v3/tenants returns the caller's memberships. GET .../channels, GET .../presence,
  WS .../channel/{channelId}?v=1&name=... (X-PTT-Protocol: 2 supported).
- POST /api/v3/activate {code,name,pin} returns {deviceId,token}; for an existing device supply
  X-PTT-Token and leave pin blank. Never send secrets in query parameters.
- Protected presence uses X-PTT-Presence-Pins header, only after tenant authorization.
- Persistent configuration uses atomic file replacement; keep a single writer/server process.
- New tenant deletion retains its old channel file as an offline archive, never reuses UUIDs.

## Before deployment
Back up the actual Proxmox container configuration, .env (private), Docker volume and channel
file offline, verify restoration. Inventory channels 21..99. First boot refuses legacy
directory rows above 20 rather than silently dropping them; manual migration is required.
The existing family channel file is copied (not moved) only on first initialization.
Do not enable until client activation, secure storage, UI, cross-tenant RX, migration,
revocation and abuse/integration tests are complete. Existing shared-token holders cannot
self-enroll into family; issue a separate approved invitation for each device.
The current production branch and backup branches remain unchanged.

## Offline migration preflight
Run on an offline copy, not the live volume:

```bash
python3 scripts/plan-tenant-migration.py channels-backup.json
```
If IDs above 20 are reported, explicitly map them to unused IDs 1..20 or omit them from
the new copy using --map OLD:NEW or --discard OLD. Never overwrite the original.
Use --output NEW-FILE only after all IDs are resolved. PIN verifier fields are preserved
without being printed. The output must be validated on a staging server before use.

An existing device's administrative PIN is independent of the local parent gate. Changing
the environment PIN after first initialization does not reset the stored verifier; a recovery
procedure must be finalized before production. Disconnect alone is a kick, not access revocation.

## Multi-RX entitlement
Each membership has an explicit mayMultiRx permission, default false. An authorized administrator
can grant or withdraw it. Additional WebSockets send X-PTT-Receive-Only: 1; the relay refuses
floor requests from them and allows at most one primary TX-capable socket per device across all
tenants. Revocation of the permission closes only its RX-only sockets. Client integration remains
required before deployment.

### Super administrator's own desktop radio

POST `/api/v3/super/tenants/{tenantId}/own-radio` requires the bootstrap token and an elevated Super Admin session. The body contains `name` and optionally the existing radio `deviceToken`. It creates or reuses a separate revocable device credential, adds ordinary membership without consuming an invitation, respects suspension and device limits, and is idempotent for an existing membership. Existing roles and permissions remain unchanged. The bootstrap credential must never be used by the desktop radio transport.

Device descriptions: `PUT /api/v3/device/description` accepts `platform`, `manufacturer`, `model` from the authenticated radio device itself. Descriptions are optional, are returned only in authorized tenant device lists, and are display hints, not identity or authentication. Older records default to no description. No serial numbers or hardware IDs are required.
