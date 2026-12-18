# Proxify

A **100% client-side** Minecraft **1.21.1 (NeoForge)** mod that streams your **Spotify** desktop audio straight into **Simple Voice Chat** using **Windows WASAPI Process Loopback** — no server mod, no virtual audio cable, and no Spotify login required.

## Features
- **Zero-Setup Process Audio Capture (Windows 10 build 20348+ / Windows 11):** Silently taps *only* `Spotify.exe` (or any target `.exe` you choose) while you continue listening through your headphones normally.
- **100% Client-Side:** Uses Simple Voice Chat's `MergeClientSoundEvent`, so it works on any server running Simple Voice Chat without installing anything on the server.
- **Auto-Ducking:** Smoothly lowers music volume while you talk into your mic and fades it back up when you stop.
- **Smart Pause Detection:** Stops sending frames when Spotify is paused so your speaker icon doesn't stay lit.
- **In-Game Controls & Settings:**
  - `K` — Toggle music broadcast ON/OFF
  - `O` — Open Proxify Settings (also accessible via the NeoForge Mods screen)
  - Optional keybinds for Volume Up / Volume Down
  - Top-left HUD status pill when broadcasting

## Requirements
- **Minecraft:** 1.21.1
- **Mod Loader:** NeoForge (`21.1+`)
- **Required Mod:** [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat) (`voicechat_api >= 2.5.0`)
- **OS:** Windows 10 (build 20348 / 21H2+) or Windows 11

## Building from Source

### 1. (Optional) Rebuild the Native Windows WASAPI Helper
The pre-compiled helper is bundled at `src/main/resources/natives/windows-x64/proxify-wasapi-capture.exe`. To rebuild it with MSYS2 UCRT64 `g++`:

```powershell
powershell -ExecutionPolicy Bypass -File native\build-native.ps1
```

### 2. Build the Mod JAR
Use JDK 17 or JDK 21 to run Gradle (Gradle's Foojay toolchain resolver automatically provisions JDK 21 if needed):

```powershell
.\gradlew.bat build
```

Output JAR: `build/libs/proxify-1.0.0.jar`

### 3. Test in Development Client
```powershell
.\gradlew.bat runClient
```
*(Simple Voice Chat for NeoForge 1.21.1 is pre-configured as a `runtimeOnly` dev dependency.)*
