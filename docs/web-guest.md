# Temporary browser access (v2.3.3)

The multitenant server includes a browser radio served from /guest/. No app installation
or extra exposed TCP port is needed. Use the existing HTTPS reverse proxy and enable
WebSocket upgrades for /guest/channel and /guest/direct.

In /admin/ → Tenants → Guest access, select an enabled channel or an enrolled user's
nickname, enter a guest display name and choose 1 h, 3 h, 24 h, 7 days, 30 days or 365 days.
Copy the generated link and share only with the intended guest. The link is displayed once.
It may be reopened until it expires or is revoked; it is not a single-use activation code.
There is one active radio per invitation. Direct guest access requires the existing
reliable delivery service and target devices with known platform metadata.

The invitation secret is a random 256-bit value in the URL fragment (not a query parameter).
The fragment is never sent with the page request; the browser sends the credential in a
dedicated HTTP header or the first WebSocket frame over TLS. Only its SHA-256 hash is
stored in the existing tenant file. Guest credentials are not accepted by ordinary radio
or admin APIs. A channel grant is tied to the exact access-policy epoch, so changing a
channel PIN or enabling/disabling it invalidates earlier links. The guest does not need
the channel PIN. A direct grant is bound to the existing device IDs of the assigned
nickname; it does not automatically include devices enrolled later. The guest name
must be unique among direct contacts in that tenant. The assigned contact sees the guest
as a desktop-class direct recipient. Direct messages use the existing reliable delivery
store; group transmissions by guests are live-only.

Revoke an invitation from the same admin panel. Channel sockets are removed immediately;
direct sockets recheck authorization at each frame and on a 500 ms idle guard. All sockets
have a deadline at the invitation expiry. Do not copy the secret into access logs.
Use HTTPS, maintain normal proxy connection/rate limits, and do not share links publicly.

The browser needs Web Audio / AudioWorklet, microphone permission and a user gesture
to unlock audio. Audio is 16 kHz mono PCM. The microphone track is disabled until a
PTT grant. A guest has no VOX, Multi-RX, channel selector, contacts catalog or archive
access. Closing or hiding the page may interrupt communication; mobile browsers are
not guaranteed to run in the background. Browser and native-client interoperability
should be smoke-tested on Android Chrome, desktop Firefox/Chrome, and iOS Safari.

No additional environment variables or volumes are required. The guest routes are
installed only in multitenant mode. Existing credentials and database remain unchanged
apart from the backward-compatible guests field in tenants.json.
