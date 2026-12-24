# Jukebox

An Apple Music player for the Light Phone III. Browse albums and playlists, search with a swipe keyboard, and control playback with the screen off.

<p align="center">
  <img src="screenshots/library.png" width="240" alt="Albums with a mini player">
  <img src="screenshots/player.png" width="240" alt="Track details and playback controls">
  <img src="screenshots/queue.png" width="240" alt="Current track and queue">
</p>

Captured in the Light Phone III simulator with fictional artists, albums and tracks.

**Source only.** To use Jukebox you need an Apple Music subscription, your own Apple Developer Program membership, the MusicKit Android SDK and a sign-in service you operate. This repository provides the Android client. It includes no hosted service, server implementation, credentials or prebuilt APK.

## Using Jukebox

- Choose **For You**, **Playlists**, **Albums** or **Artists** to browse. Search covers your library and the Apple Music catalog.
- Tap a song to play it. Swipe right to play it next or last. Swipe left for radio, library and playlist actions.
- Open the mini player to manage the queue, shuffle, repeat or set a sleep timer.
- Hold a volume key to skip tracks. You can disable this in Settings. Headphone and Bluetooth controls work during background playback.

Music streams through Apple's player. Jukebox has no offline audio downloads.

## Build and sideload

Use JDK 17, the Android SDK with platform 36 and platform-tools, and a computer with Git. The commands below assume macOS or Linux. Set `ANDROID_HOME` to your Android SDK directory.

1. [Set up your sign-in service](docs/authentication.md). You can compile with the placeholder URL, but sign-in requires a working service.
2. Clone Jukebox and a separate [Light SDK](https://github.com/lightphone/light-sdk) checkout. The commands move the SDK's example tool aside and pin the revision used to test this build.

   ```sh
   git clone https://github.com/sevgjan/light-jukebox.git
   git clone https://github.com/lightphone/light-sdk.git jukebox-build
   cd jukebox-build
   git checkout caf6f4135b7163d9221790e9b8e8912f6b09a19a
   mv tool ../jukebox-sdk-example
   cp -R ../light-jukebox/tool ../light-jukebox/musickit .
   printf '\ninclude(":musickit")\n' >> settings.gradle.kts
   mkdir -p musickit/libs
   ```

3. Download [MusicKit for Android](https://developer.apple.com/musickit/) from Apple. Copy these two files from SDK 1.1.4 into `jukebox-build/musickit/libs/` locally.

   - `MediaPlayback-release-1.1.4.aar`
   - `MusicKitAuth-release-1.1.5.aar`

4. Set `SignInService.BASE` in [SignIn.kt](tool/src/main/kotlin/io/github/sevgjan/jukebox/SignIn.kt) **in the build checkout** to your service's HTTPS origin, without a trailing slash.
5. From `jukebox-build`, run the tests and build for your phone.

   ```sh
   ./gradlew -DlightSdk.toolOnly=true :tool:testDebugUnitTest :tool:assembleDebug
   ```

6. Enable USB debugging on the Light Phone III, connect it by USB and authorize the computer. Install the local build.

   ```sh
   adb install -r tool/build/outputs/apk/debug/tool-debug.apk
   ```

Open Jukebox and tap **Sign in**. Finish Apple's sign-in in Chromium on the same phone, then return to Jukebox. If sign-in times out, start a new session.

The optional color setting requires a separate system permission. Only grant it if you want Jukebox to change the display's grayscale setting.

```sh
adb shell pm grant io.github.sevgjan.jukebox android.permission.WRITE_SECURE_SETTINGS
```

Both build variants use the Light SDK's public development signing key. Anyone with that key can sign an update. Only install builds you trust.

## Data and privacy

The client stores sign-in tokens on the phone and sends them to Apple for music requests. Your service handles the Music User Token during sign-in and developer token renewal. Library lists and optional artwork are cached locally. Sign out in Settings to clear the local session and cache.

## License

The [MIT license](LICENSE) covers Jukebox's original code. See [third-party notices](THIRD_PARTY_NOTICES.md) for dependencies. Jukebox is an independent project, unaffiliated with Apple or Light. It is outside the Light Tool Library.

---

More tools for the Light Phone III: [lp3.sevgjan.dev](https://lp3.sevgjan.dev)
