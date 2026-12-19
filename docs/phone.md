# Full-duplex telephone (2.6)
Authenticated native clients negotiate X-PTT-Phone: 1 on the existing direct signaling socket.
One call per account, ring all eligible devices, first answer wins. Only selected authenticated peers exchange SDP; no audio, SDP or TURN credentials in the archive or call logs.
No additional service is required on networks allowing direct ICE. Default STUN: stun:stun.l.google.com:19302 (external service, configurable).
For restrictive NAT configure coturn with use-auth-secret and a strong static-auth-secret, then set PTT_PHONE_TURN_URL (turn:your-host:3478 or turns:your-host:5349) and PTT_PHONE_TURN_SECRET on WT server. Expose TURN listeners and its configured UDP relay port range; use TLS for turns. Credentials are generated at acceptance and expire after one hour. Never embed the shared secret in the client or repo.
An established call can resume its authenticated signaling socket for up to 15 seconds after a disconnect. Native ICE may recover on the same connection; if it fails, call again. Phone calls do not use deferred delivery and audio is not recorded. Existing radio and web clients remain compatible.
