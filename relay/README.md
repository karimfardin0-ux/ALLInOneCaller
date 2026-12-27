# PeaceMode media relay

The built-in public link option works without this server. For direct PeaceMode delivery, set up this relay and enter its HTTPS address in **Settings → Privacy & Messaging → Internet media setup**. Select **Use original PeaceMode relay API** before verifying. Both users need the same address and must verify their own numbers. People receiving a link SMS need a browser and internet access.

## Deploy

1. Use a Linux host with Python 3.10 or newer, Caddy, and a domain that points to the host. Expose HTTPS through Caddy. Keep the Python service bound to loopback.
2. Set up a Twilio Verify service that can send SMS codes to your intended countries. Store these environment variables in the service manager's private environment file. Keep verification credentials on the server.

   | Variable | Value |
   | --- | --- |
   | `TWILIO_ACCOUNT_SID` | Twilio account SID |
   | `TWILIO_AUTH_TOKEN` | Twilio auth token |
   | `TWILIO_VERIFY_SERVICE_SID` | Verify service SID beginning with `VA` |
   | `PEACE_DATA_DIR` | Private writable directory for SQLite and attachment files |
   | `PEACE_VERIFY_HOURLY_CAP` | Server-wide limit for verification-code requests. Defaults to 100 per hour. Set a smaller cap for a personal deployment. |
   | `PEACE_RELAY_HOST` | Public host name for Caddy, such as `media.example.com` |

3. Run `python3 relay.py` from this directory as a dedicated service account. Keep its state directory private and run one instance against it. The server listens on `127.0.0.1:8080`. Run Caddy with the supplied Caddyfile and the host name environment variable. Keep request logging off for this host because media links contain private access tokens.
4. Check `https://YOUR-HOST/health` for `{"ok":true}`. In PeaceMode, enter `https://YOUR-HOST`, enter the number with its country code, and verify the SMS code.

## Delivery and data

- A successful verification binds one active device token to a phone number. Verifying a second device with the same number replaces the first session. Sessions expire after 90 days. The relay stores a hash of each token.
- The first completed upload chooses its path. Verified recipients seen in the past 24 hours receive the attachment in PeaceMode. A double tick confirms the receiving device has saved it. Other numbers receive a carrier SMS with the uploaded file's link, subject to the sender's SMS permission and selected SIM.
- Links and remote media expire after seven days. Recipients who have saved a copy keep it locally. A link can be forwarded by anyone who has it, so share sensitive files only with people you trust. The relay operator can access stored attachments, phone numbers, and captions. Transport uses HTTPS. Regular texts, call records and My Notes stay outside the relay.
- **Delete for everyone** removes the file immediately on the relay. Direct recall records remain available to the recipient app until acknowledged or until 90 days after upload. The receiving app purges its chat copy on sync. The relay preserves routing metadata for up to 90 days so recently expired direct messages can still be recalled. Downloaded copies outside the recipient's chat stay with the person who saved them.
- The app checks for new attachments and delivery receipts every five seconds while open. Android schedules background sync. Their delivery can be delayed by Doze, device restrictions or lack of connectivity. Disconnecting or switching delivery off stops this device's sync. If the phone is offline when switched off, its relay presence ages out.
- Attachments up to 25 MiB can be sent. Large JPEG photos are reduced when compression saves space. GIFs and other attachment formats retain their data. The relay has a 100 MiB per-sender quota and a 10 GiB total quota for retained media.
- Carrier SMS charges and verification-service charges depend on the SIM, provider and plan. Plain SMS and automated call replies keep using the carrier. Switching Internet Media Delivery off makes new attachments use the installed carrier MMS path.

## Verify before opening access

Run `python3 test_relay.py` to exercise the HTTP protocol locally with an isolated test verifier. Use two verified PeaceMode test numbers on the hosted relay to confirm an image renders and gets a double tick. Use a third number with no relay account to check the link SMS and open its attachment. Try one failed upload with data disabled and tap **Resend** after reconnecting. Add a photo to **My Notes** with data disabled and reopen it.
