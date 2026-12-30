# AudioSync — Universal Dual-Phone Bluetooth Audio Sync

Play the same media audio simultaneously through **any two Bluetooth earbuds** (any brand, any codec) using two Android phones (Android 10+), with **no root required** and **automatic acoustic latency calibration**.

## How It Works

1. **Phone 1 (Sender)** plays audio locally to **Earbud A** via Bluetooth A2DP and captures the system media stream using `AudioPlaybackCapture` (`MediaProjection`).
2. Phone 1 streams raw 48 kHz 16-bit stereo PCM in 5 ms UDP packets (980 bytes/packet, no fragmentation) over Wi-Fi or Phone 1's mobile hotspot.
3. **Phone 2 (Receiver)** plays the stream to **Earbud B** via Bluetooth A2DP using an adaptive jitter buffer with drift compensation.
4. **Auto-Sync (Acoustic Calibration):**
   - Both phones align their monotonic clocks over UDP (`t1, t2, t3, t4` NTP-style pings).
   - Hold both earbuds near Phone 1's microphone and tap **Auto-Sync**.
   - Phone 1 plays a 25 ms Hann-windowed chirp (`1.5–4.5 kHz`) through Earbud A, then triggers Phone 2 to play the same chirp through Earbud B.
   - Normalized cross-correlation measures the exact arrival time of both earbuds and automatically sets Phone 2's delay to `L_A - L_B`.
   - If Earbud B is slower than Earbud A, the app tells you to **swap earbuds between Phone 1 and Phone 2**.

## How to Build the APK

### Option 1: Android Studio (GUI)
1. Open `c:\Users\rahul\OneDrive\Desktop\Audio_sync` in **Android Studio**.
2. Wait for Gradle Sync to finish (it will download AGP/Kotlin/AndroidX dependencies automatically).
3. Go to **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Install `app/build/outputs/apk/debug/app-debug.apk` on both phones.

### Option 2: Command Line (JDK 17 + Android SDK)
```powershell
# With ANDROID_HOME set and JDK 17+ active:
gradle assembleDebug
adb install app\build\outputs\apk\debug\app-debug.apk
```

## Notes
- Works with any media app that permits `AudioPlaybackCapture` (YouTube, Spotify, local players, browsers, games). DRM-protected video apps (e.g., Netflix) may output silence due to Android's DRM policy.
- For best results outdoors, turn on **Phone 1's mobile hotspot** and connect Phone 2 to it.
- Keep volume moderately high during **Auto-Sync** so the microphone catches both chirps cleanly.
