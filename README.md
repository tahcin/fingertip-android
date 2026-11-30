# Fingertip for Android

Flat touch panels on microwaves, washing machines, AC remotes and lift panels have no bumps a blind person can feel. Fingertip lets them use one with a phone: point the camera at the panel, hover a finger just above it, and the phone speaks the key under the fingertip. Say "reheat for two minutes" and a parking-sensor beep guides the finger to each key in turn, then the phone reads the display back.

This is the Android app of Fingertip, built for Google's #BuildHybridAI hackathon. The web app (Chrome with Gemini Nano) uses the same prompts, the same per-job inference policy and the same saved-panel format, so a panel mapped on one platform loads on the other.

## What it does

| Step | What happens | Where it runs |
|---|---|---|
| Talk | One big Talk button (or hold volume down). Android SpeechRecognizer, on-device when the phone has an offline language pack | On the phone when possible |
| Understand | Common commands ("where is Start", "two minutes", "read the display") are matched by code instantly. Anything else goes to one `understand` call that returns intent, key, steps and a sentence to say | Code first, then `PREFER_ON_DEVICE` (Gemini Nano, cloud fallback) |
| Map | One frame of the panel becomes labelled key boxes. Framing advice if keys touch the edge of the picture | `PREFER_IN_CLOUD` (Gemini Nano maps offline, guided by the last known labels) |
| Touch | CameraX frames, MediaPipe Hand Landmarker finds the index fingertip, the key under it is spoken with Android TextToSpeech, with earcons and haptics on key boundaries | On the phone only, no model call |
| Do a task | Timed cooking is built by rules instantly. Other plans come from the model and are checked by code; a plan that fails the check escalates to the cloud (`ONLY_IN_CLOUD` with the key names as an enum), then to rules | Rules, then `PREFER_ON_DEVICE`, then cloud |
| Read display | The display box is cropped and read, also after each key press in a task | `PREFER_ON_DEVICE` |
| Share | A panel is saved with a 160x90 greyscale outline (never a photo). A six-digit code loads it on another phone or laptop, and edge-image alignment moves the keys onto this camera's view | Firestore for the share; alignment on the phone |

Every result in the "What ran where" list carries a badge (Gemini Nano on device, In cloud, Rules on device, or On device with no model) and says exactly what was sent. The camera feed never leaves the phone; only the one mapping photo goes to the cloud, and not even that when Gemini Nano maps it.

## How Firebase AI Logic hybrid inference is used

- `app/src/main/java/tech/tahcin/fingertip/ai/Ai.kt`: every model call. Each job has its own `InferenceMode` through `OnDeviceConfig`, and every `GenerativeModel` is cached so on-device sessions stay warm. `response.inferenceSource` drives the badge.
- `app/src/main/java/tech/tahcin/fingertip/ai/Config.kt`: Remote Config parameter `cloud_model` picks the cloud model without a new APK.
- `app/src/main/java/tech/tahcin/fingertip/core/Plan.kt`: `parseDuration`, `checkPlan`, `rulePlan`, `quickIntent`, `matchKey`, `framingAdvice`. The model proposes; code decides.
- `app/src/main/java/tech/tahcin/fingertip/AppModel.kt`: the flow: quick intent, then `understand`, then plan checks and cloud escalation, progress ticks while a model is thinking.
- `app/src/main/java/tech/tahcin/fingertip/core/Engine.kt`, `FingerTracker.kt`, `HitTest.kt`, `Sound.kt`: the live loop (no model calls).
- `app/src/main/java/tech/tahcin/fingertip/data/Store.kt` and `core/Align.kt`: saved and shared panels, and on-device realignment.
- `app/src/main/java/tech/tahcin/fingertip/FingertipApp.kt`: App Check (debug provider).

Firebase products: Firebase AI Logic (`firebase-ai` and `firebase-ai-ondevice`), App Check, Remote Config, Anonymous Authentication and Cloud Firestore.

## Eyes-free controls

- Hold volume down (or tap it): Talk. A tap while guiding stops the guidance.
- Volume up: map the panel, or move to the next step while guiding.
- Every control is a large button with a TalkBack label, and everything the app says is also shown as a caption.

## Build

Requirements: JDK 21 and the Android SDK (compile SDK 37.1, build tools 36 or later).

1. Create a Firebase project with Firebase AI Logic (Gemini Developer API), Anonymous Authentication and Cloud Firestore. Add an Android app with package `tech.tahcin.fingertip` and put its `google-services.json` in `app/` (the one in this repo points at the hackathon project).
2. App Check: register the Android app in App Check, then add a debug token under "Manage debug tokens". Put the same value in `secrets.properties` at the repo root (git-ignored):
   ```
   APPCHECK_DEBUG_TOKEN=your-debug-token-uuid
   ```
   Without it, the debug provider prints a token to logcat that you can register instead.
3. Firestore rules used for sharing: `shares/{code}` is readable by any signed-in user for 24 hours; create requires `owner == request.auth.uid` and `created == request.time`. `users/{uid}/panels/{id}` is readable and writable by that user only.
4. Build and install:
   ```
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

## Testing notes

- Gemini Nano runs only on phones with AICore support (recent Pixel and Galaxy flagships). On other phones every job uses the cloud model, and the status chip says so. The code path is the same either way.
- Debug builds accept test commands without a microphone:
  ```
  adb shell am broadcast -a tech.tahcin.fingertip.COMMAND -p tech.tahcin.fingertip --es text "reheat for two minutes"
  adb shell am broadcast -a tech.tahcin.fingertip.COMMAND -p tech.tahcin.fingertip --es code 123456
  ```
  Results are logged under the `Fingertip` logcat tag.
- In the Android emulator, MediaPipe's GPU delegate fails at inference, so the app switches to CPU hand tracking by itself. Real phones use the GPU.

## Credits

- Hand tracking: [MediaPipe](https://github.com/google-ai-edge/mediapipe) Hand Landmarker model (Apache-2.0)
- AI: Firebase AI Logic with Gemini and Gemini Nano
- Built with help from an AI coding assistant.

Licensed under Apache-2.0.
