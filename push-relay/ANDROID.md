# Push delivery for Android builds

The app can use OpenCode's experimental push API without a server plugin. To build for your own delivery infrastructure:

1. Register each Android application ID you ship in one Firebase project: `dev.minios.ocremote` (Full), `dev.minios.ocremote.play` (Play), and append `.debug` for the debug variants. Enable the Firebase Cloud Messaging HTTP v1 API.
2. Deploy the [Android relay](README.md) using the same Firebase project. Store the service account credentials and relay sealing key **only on the worker**. Never put them into the APK, the client JSON or the repository.
3. Download the Firebase Android **client** `google-services.json` with the matching packages. Put it in `app/` (ignored by Git), or pass `-POC_FIREBASE_CONFIG=/absolute/path/google-services.json`.
4. Build with the relay's HTTPS origin, without a path:

   ```sh
   ./gradlew :app:assembleFullDebug -POC_PUSH_RELAY=https://push.example.org
   ```

   `OC_PUSH_RELAY` can also be an environment variable. Missing config or an unmatched package disables push for that variant. A configured build embeds the client settings and relay origin, which are public.

5. Grant notification permission and connect to a server supporting `GET /api/experimental/push`. Check the registration count in **Settings → Notifications → Background notifications**. Each connected server needs outbound HTTPS access to the relay. The relay never needs inbound access to the OpenCode server.

## Delivery behavior

The phone registers a separate public key and opaque callback for each connected remote profile. The server encrypts the session alert before sending it to the relay. The relay and Firebase handle delivery metadata, not the cleartext answer. Device keys stay in Android Keystore-protected storage outside backups. Explicit disconnect disables that profile's push actions locally even if the server is offline.

Push alerts for questions and permission requests open the originating conversation for review. A completed turn can offer an inline reply if confirmation is off. Sending a reply requires access to the original server and a fresh check that the turn is still current. A managed local server still needs its own live connection.

## Verification

Use an isolated Google Play emulator or test phone. Start a task from another client, background OC Remote, and check that a registered server delivers one alert. Verify that responding to a question on the other client clears its card. Test a normal process eviction separately from Android's **Force stop**, which blocks delivery until the app is opened again. Check direct reply with and without network access to the server.

Connect a second, incompatible server: Automatic must keep the persistent connection for that server. In Push only, it will have no background alerts. Switch to Persistent connection and check that push registration is removed on reachable servers. Test token renewal, permission revocation, offline recovery, and a switch back to Automatic.
