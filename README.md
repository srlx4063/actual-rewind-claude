# Rewind (NeoForge 1.21.1)

A client-side replay mod in the spirit of Flashback / Replay Mod. Record any time, then watch it back with a free camera.
Original implementation with its own file format (`.rewind`), so it can't open Flashback or Replay Mod files.

## Build

Needs JDK 21 and Gradle 8.8+ (or just open the folder in IntelliJ, which sets Gradle up for you).

    gradle wrapper --gradle-version 8.10.2   # one-time, creates ./gradlew
    ./gradlew build                          # jar ends up in build/libs/rewind-0.1.0.jar
    ./gradlew runClient                      # optional: launch a dev client

Drop the jar into your `mods` folder (NeoForge 21.1.x). If `neo_version` in `gradle.properties` is too old/new, set it to any 21.1.x release.

## Use

Recording
- **F9** start / stop recording (works any time, singleplayer or multiplayer). A blinking REC counter shows in the corner.
- Files are saved to `.minecraft/rewind-replays/`. Leaving the world also stops and saves.

Watching
1. Load any **singleplayer** world. A flat creative world is ideal; nothing in it is modified.
2. Press **F10** (or the *Replays* button on the pause menu) and click a replay.
3. You are now a spectator free-cam inside the recorded world. Your recorded player is visible as a normal player model.

| Key | Action |
| --- | --- |
| K | pause / resume |
| J / L | skip back / forward 5 s (hold Shift: 30 s) |
| , / . | slower / faster (0.1x to 16x) |
| O | exit replay (returns to title screen) |

All keys are rebindable under Controls > Rewind.

## How it works

- Recording starts with a snapshot built from your client (login, chunks, entities, player list), then logs every clientbound packet with a tick stamp, plus a per-tick sample of your own player (servers never send you your own movement).
- Playback feeds those packets into the client's own packet listener inside a singleplayer host world, drops real server traffic, and turns you into a spectator camera.

## Known limitations (v0.1)

- Replays are watched from inside a singleplayer host world; closing the replay returns to the title screen.
- Use the same Minecraft version and mod set for recording and watching.
- Your own first-person actions that never go through the server (your own footstep/place sounds, GUI, inventory) aren't recorded.
- Whole file is loaded into RAM on open; very long recordings (hours) will use a lot of memory.
- Backwards seeking replays from the start (fast, but not instant on big recordings).
- No camera paths / keyframes / video export yet.
