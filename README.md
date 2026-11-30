# Fingertip for Android

Fingertip lets a blind person use a flat touch panel (microwave, washing machine, AC remote, lift panel) by pointing a phone at it. The phone speaks the key under your fingertip as you slide across the panel, guides your finger to the right keys for a task with a parking-sensor beep, and reads the display back to you.

This is the Android app of Fingertip, built for Google's #BuildHybridAI hackathon. It uses the same prompts and the same per-job inference policy as the web app.

## How it works

| Step | What happens | Where it runs |
|---|---|---|
| Map | One still frame of the panel is sent to Firebase AI Logic, which returns every key as a labelled box | `PREFER_IN_CLOUD`: cloud Gemini, with Gemini Nano on the phone as the fallback when offline |
| Touch | CameraX frames go to MediaPipe Hand Landmarker; the index fingertip is hit-tested against the map; the key is spoken with Android TextToSpeech, with earcons and haptics on key boundaries | On the phone only, no model call |
| Do a task | "Reheat for two minutes" becomes a key sequence; a stereo beep that speeds up as you get closer guides your finger to each key, then says "press now" | `PREFER_ON_DEVICE`: Gemini Nano on supported phones, cloud otherwise |
| Read display | The display region is cropped and read | `PREFER_ON_DEVICE` |
| Describe layout | A short spoken overview of the key layout | `PREFER_ON_DEVICE` |

Every AI result shows a badge saying whether it ran on the device or in the cloud, and what was sent. The camera feed never leaves the phone; only the one mapping photo goes to the cloud, and not even that when Gemini Nano maps it.

Firebase products: Firebase AI Logic (hybrid inference, `firebase-ai` + `firebase-ai-ondevice`), App Check (debug provider), Remote Config (`cloud_model`).

## Eyes-free controls

- Volume up: map the panel (next step while guiding)
- Volume down: say a task, or say "read the display" or "describe the layout" (stop while guiding)
- All controls are large buttons with TalkBack labels.

## Build

Requirements: JDK 21, Android SDK (platform 36, build tools 36).

1. Add `app/google-services.json` from your Firebase project (Android app with package `tech.tahcin.fingertip`), with Firebase AI Logic (Gemini Developer API) enabled.
2. App Check: register the Android app in App Check, then add a debug token in "Manage debug tokens". Put the same value in `secrets.properties` at the repo root:
   ```
   APPCHECK_DEBUG_TOKEN=your-debug-token-uuid
   ```
   This file is git-ignored. Without it, the debug provider prints a token to logcat that you can register instead.
3. Build and install:
   ```
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

Gemini Nano runs only on phones with AICore support (for example recent Pixel and Galaxy flagships). On other phones every job uses the cloud model, and the app says so in the status chip.

## Credits

- Hand tracking: [MediaPipe](https://github.com/google-ai-edge/mediapipe) Hand Landmarker model (Apache-2.0)
- AI: Firebase AI Logic with Gemini and Gemini Nano

Licensed under Apache-2.0.
