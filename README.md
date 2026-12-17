# Jarvis — ChatGPT Live Mirror

Read-only live screen mirroring from the official ChatGPT Android app to one browser viewer.

## Target
- Cloudflare workers.dev account subdomain: `eblueman`
- Worker script name: `jarvis`
- Resulting URL: `https://jarvis.eblueman.workers.dev`

Cloudflare Worker URLs use `<worker-name>.<account-subdomain>.workers.dev`; the bare account suffix is not itself a Worker URL.

## Security
- Session creation requires the Worker secret `OWNER_KEY`.
- Each session uses independent 256-bit host and viewer tokens.
- One host and one viewer; two-hour session expiry.
- Session ends when the host disconnects.
- Video is peer-to-peer WebRTC; Cloudflare relays signaling only.
- Android requires explicit MediaProjection consent and displays its system sharing indicator.
- Viewer links are bearer credentials. Anyone with the link can watch until session end.

## Cloudflare
Worker: `jarvis`; Durable Object class: `MirrorRoom`; binding: `ROOMS`.
Set a strong `OWNER_KEY` secret before creating sessions:
```bash
cd cloudflare
npx wrangler secret put OWNER_KEY
npx wrangler deploy
```

## Android
The Android companion prompts for the owner key and requests Android screen-capture permission for every session. Configure its base URL as `https://jarvis.eblueman.workers.dev`.

## Notes
STUN-only WebRTC will not work on every restrictive network; a TURN relay may be needed. Enable Do Not Disturb and hide notifications before sharing. This source repository is not a signed APK; build and test on the target device before production use.
