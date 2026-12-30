# হ্যান্ড এফেক্ট (Hand Effect App)

Native Android অ্যাপ — ক্যামেরায় হাত ট্র্যাক করে রিলের মতো এফেক্ট, lag ছাড়া smoothly চলার জন্য বানানো।
Space (ওয়েব) সংস্করণে ব্রাউজার + ফ্রেম পাঠানোর কারণে lag হতো; এই অ্যাপে সবকিছু ফোনের ভেতরেই হয়।

## মোড

1. **এক্স-রে হাত** — হাতের ওপর স্ক্যান বক্স আর গোলাপি হাড়ের লাইন।
2. **লাইন আঁকো** — বুড়ো আঙুল-তর্জনী জোড়া লাগিয়ে (pinch) যেখানে খুশি ফ্রি লাইন আঁকো; ছাড়লেই সেটা তার হয়ে যাবে, অন্য হাতের আঙুল ছুঁলেই বাজবে। ফিক্সড লাইন নয়।
3. **গিটার তার** — দুই হাতের আঙুলের মাঝে তার; আঙুল দ্রুত নাড়ালে/টানলে বাজবে।

শব্দ অ্যাপের ভেতরেই synth দিয়ে তৈরি (Karplus-Strong), বাইরের ফাইল নেই।
স্ক্রিনের ওপরে FPS + লেটেন্সি মিটার থাকে, যাতে smoothness নিজে যাচাই করা যায়।

## Lag কমানোর ব্যবস্থা

- Kotlin + CameraX + MediaPipe Tasks HandLandmarker, **GPU delegate** প্রথমে, fail হলে CPU fallback।
- Analysis ফ্রেম ছোট (640×480), `STRATEGY_KEEP_ONLY_LATEST` — ফ্রেমের queue জমে না, সবসময় সর্বশেষ ফ্রেম প্রসেস হয়।
- `LIVE_STREAM` async detect — MediaPipe নিজেই ব্যস্ত থাকলে পুরোনো ফ্রেম ফেলে দেয়।
- Overlay smoothing হালকা (alpha 0.65) — হাতের সঙ্গে লেগে থাকে, পেছনে টানে না।
- PreviewView PERFORMANCE মোড, শব্দ cached buffer থেকে সঙ্গে সঙ্গে।

## Build / Run

- GitHub-এ push হলেই Actions debug + release APK বানিয়ে Release-এ দেয়।
- লোকাল: Android Studio-তে খুলে Run, অথবা `gradle :app:assembleDebug` (Gradle 8.7+, JDK 17)।
- `hand_landmarker.task` মডেল build-এর সময় Google-এর অফিসিয়াল storage থেকে নামে
  (`storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task`),
  repo-তে binary রাখা হয় না।

## Signing ও আপডেট

- Release signing key GitHub Actions secrets-এ থাকে:
  `ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`।
  Secrets না থাকলে release APK debug key দিয়ে সাইন হয় (শুধু প্রথম build-এর জন্য)।
- অ্যাপ চালু হলে repo-র `version.json` চেক করে; নতুন `versionCode` থাকলে
  in-app আপডেট ডাউনলোড করে ইনস্টলার খোলে।
- প্রতিটা আপডেটে `app/build.gradle.kts`-এর `versionCode`/`versionName` আর
  `version.json` দুটোই bump করতে হবে, `version.json`-এর `apkUrl` নতুন tag-এর দিকে রাখতে হবে।

## ডাউনলোড

GitHub Releases থেকে `hand-effect.apk`।
