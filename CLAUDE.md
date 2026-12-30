# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

The project rules are in AGENTS.md and apply here too:

@AGENTS.md

## Commands

The Android build needs JDK 21, SDK Platform 37, Build Tools 36.0.0+, NDK 27.0.12077973 and CMake 3.22.1 (set `ANDROID_HOME`, or `sdk.dir` in `local.properties`). The first build downloads Oboe and libusb. See `docs/BUILDING.md`.

```sh
./gradlew :app:assemblePhoneDebug                                  # debug APK
./gradlew :sharedUi:testDebugUnitTest :app:testPhoneDebugUnitTest  # JVM tests, as CI runs them
./gradlew :app:testPhoneDebugUnitTest --tests "in.melo.utils.TranslationsTest"   # one class (append .method for one test)
./gradlew :app:lintPhoneDebug
./gradlew :app:compileTvDebugKotlin    # CI compiles TV only on main, so check it when changing code the TV app shares
bash scripts/check-ui-tokens.sh        # UI token check, runs in CI; needs only Python 3
```

Device tests (`app/src/androidTest`) that use real services or accounts skip themselves unless their instrumentation argument is set (`youtubeAudio`, `spotifyPlaylistWrite`, `spotifyIntegration`, `lyricsNetwork`...; see the `assumeTrue` at the top of each). A skipped test is not a pass.

```sh
adb shell am instrument -w -r -e youtubeAudio true \
  -e class in.melo.playback.YouTubePlaybackSignalTest \
  in.melo.test/androidx.test.runner.AndroidJUnitRunner
```

Useful Gradle properties: `-PmeloTestApplicationId=<id>` installs beside the regular app, keeping its account and downloads (and leaves Firebase out); `-PmeloNoInternet` makes a debug build that cannot open a socket.

The servers build on their own:

```sh
cd backend && go test ./...              # one test: go test ./party -run TestName
cd stats-api && npm test                 # npm run typecheck and npm run dev need npm install first
```

## Layout

- `app`: the Android app. Flavours: `phone` (default), `tv` (`app/src/tv`, its own Compose UI over the same model and playback) and `island` (the phone app under another package name, for some vendors' media capsules).
- `sharedUi`: Compose tokens, adaptive layout and components with no app logic.
- `native`: C++ for AutoMix, built through `app/src/main/cpp/CMakeLists.txt` along with the bit-perfect USB output.
- `backend`: the Go WebSocket server for Melo Together. `stats-api`: the Cloudflare Worker that counts open apps.
- `protocol`: notes on the official Spotify client. The audio delivery and native engine pages are research, not how Melo plays.

## Architecture

**State.** `MeloModel` (an `AndroidViewModel`) owns the accounts, catalogue, library, search and the `SpotifyPlayer`. `PlayerViewModel`, reached as `model.ui`, adapts that state for Compose and owns no audio, network or credential logic. There is no DI framework: stores are constructed directly or are singletons such as `SettingsStore.get(context)`, which holds the `AppSettings` data class.

**Items.** Everything playable or browsable is a `Music`, and its id prefix says where it comes from (`spotify:track:`, `ytm:track:`, `addon:`, `local:track:`). Code branches on helpers such as `isYouTubeTrack` and `isLocalTrack`. These ids are not the `ytm://` and `addon://` addresses the player opens, which `YouTubeUris` and `AddonUris` build from them.

**Playback.** `SpotifyPlayer` is, despite its name, the client for every source: a `MediaController` wrapper that also keeps the logical queue, only part of which is loaded in the player. `MeloPlaybackService` is the other side, and also the Android Auto library.
- The service runs two peer ExoPlayers ("decks"). `CrossfadeController` starts the *incoming* track on the idle deck and swaps roles halfway through the blend. Anything tied to a player (listeners, filters, loudness, sinks) must exist on both decks and follow the handoff.
- The media session always sees `StableSessionPlayer`, whose delegate is swapped, so never hold a reference to one deck as "the player".
- `playback/smart` analyses tracks and plans AutoMix transitions; `playback/loopmix` renders loop mixes; `playback/audio` holds the DSP chain, the sinks and bit-perfect output.
- YouTube streams resolve through InnerTubeX, then NewPipe. NewPipeExtractor is pinned, and its `Utils` class is stripped from the jar and replaced by the patched copy in `app/src/main/java/org/schabi`.

**Looks.** `MeloDesign` has four designs: Melo, Apple, Material ("Google") and Brutal. A screen keeps one entry function and one set of state and actions; layouts of their own live in `presentation/material` and `presentation/brutal`, and neither may use the other's parts. UI changes need checking in all four.

**UI tokens.** In `presentation/` and `ui/` (outside `ui/theme`), literal `RoundedCornerShape(n.dp)`, `fontSize = n.sp` and `tonalElevation =` fail the token check. Use theme tokens; real exceptions go in `scripts/check-ui-tokens.allowlist` with a reason.

**Window size.** Lay out from the space given (`sharedUi/adaptive`, `LocalWindowLayout`), not from the device or orientation. `MainActivity` handles rotation and resizing itself, without being recreated.

**Melo Together.** The server keeps a position plus the server time it was true at, and each device works out its own playhead from its measured clock offset. Read `backend/README.md` before changing `backend/` or `app/.../together/`; the two share the message format.

## Conventions

- New source files start with the Melo copyright header. Files copied from another project keep their original notice, with the Melo line added below it.
- French and Italian strings use the typographic apostrophe (’).
