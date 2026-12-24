# Sign-in service

The Android client opens Chromium and polls your HTTPS service for the result. Implement the following routes on your own server. The paths and JSON fields are Jukebox conventions. You can use any server framework that supports HTTPS, temporary storage and signing Apple developer tokens.

## Configure Apple Music

1. In [Certificates, Identifiers & Profiles](https://developer.apple.com/account/resources/identifiers/list), register a Media ID for your app and create a Media Services key configured for that ID. Record the Team ID and Key ID.
2. Store the downloaded private key in server-side secret storage. Keep it out of Git, browser scripts and the APK.
3. Follow Apple's [developer token guide](https://developer.apple.com/documentation/applemusicapi/generating-developer-tokens). Use a short-lived developer token restricted to your website's origin for the browser. Issue a separate developer token for native playback after validating the user. Choose a lifetime longer than 30 days for the native token as the client starts renewing at that point, within Apple's expiration limit.
4. Review [MusicKit user authentication](https://developer.apple.com/documentation/applemusicapi/user-authentication-for-musickit) and the authentication guide bundled with the Android SDK. Keep authorization on the device that initiated sign-in.

## Implement the client contract

### GET /signin?pair=ID

The app generates a random session ID of 32 uppercase hexadecimal characters and opens this URL on the phone. Reject missing or malformed IDs. Start a short-lived session and serve a page with a sign-in button. Load [MusicKit on the Web](https://developer.apple.com/musickit/) from Apple, configure it with the browser developer token and call `music.authorize()` from the button. Apple handles the password and verification code.

Send the resulting Music User Token to your server over HTTPS in a POST body, bound to the browser session. This internal endpoint is yours to define. Validate the token by requesting `GET https://api.music.apple.com/v1/me/storefront` with the developer token as a Bearer token and the user token in the `Music-User-Token` header. Use the returned storefront ID. On success, store the result for one retrieval and tell the user to return to Jukebox.

### GET /pair/ID

The phone polls every two seconds for up to ten minutes. Return HTTP 204 while pending. When ready, atomically consume the result and return HTTP 200 with JSON like this, substituting real values.

```json
{"v":1,"dt":"developer.token.example","mut":"example-user-token","sf":"us"}
```

The client passes the developer token, Music User Token and storefront to the native player. Expire unclaimed sessions after ten minutes or sooner. Reject attempts to reuse a completed session.

### POST /token

Read the existing user token from the `Music-User-Token` request header. The request body is empty. Verify the user with Apple as above. Reject invalid credentials with HTTP 403. For a valid user, return HTTP 200 with a renewed developer token.

```json
{"token":"renewed.token.example"}
```

## Before using real accounts

- Set `Cache-Control: no-store` on sensitive responses. Redact URLs containing session IDs, headers and request bodies from logs. Rate-limit requests and prevent cross-site submissions.
- Treat the session URL as a secret. Do not share it or open it elsewhere. The client does not independently verify that Chromium and the polling app are on the same physical device.
- Test pending, successful, expired and repeated collection with fake values. Check that an invalid user token cannot obtain a developer token.
- Point `SignInService.BASE` at your HTTPS origin and rebuild. The default `example.invalid` address deliberately has no service.
