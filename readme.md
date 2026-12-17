# AbuSefein Media Comms (v2)

An Android voice communication application built with **Kotlin**, featuring a background voice service for continuous audio communication.

## ✨ Overview

This project is an Android application designed for voice communication (intercom/comms). It includes:
- **Main Interface (`MainActivity.kt` & `activity_main.xml`):** User interface for managing and controlling voice communication.
- **Background Voice Service (`VoiceService.kt`):** Handles audio processing and voice communication in the background.
- **Automated Builds (`.github/workflows/build.yml`):** Pre-configured GitHub Actions workflow to automatically compile and package the APK.

## 📂 Project Structure

```text
AbuSefein-Media-Comms-v2/
├── .github/workflows/
│   └── build.yml               # GitHub Actions CI workflow for APK builds
├── app/
│   ├── build.gradle            # App-level Gradle configuration
│   └── src/main/
│       ├── AndroidManifest.xml # App permissions, activities, and services
│       ├── java/com/abusefein/media/comms/
│       │   ├── MainActivity.kt # Main UI activity
│       │   └── VoiceService.kt # Background voice communication service
│       └── res/
│           ├── drawable/       # App banner and graphics
│           ├── layout/         # XML layout files
│           └── mipmap-xxxhdpi/ # Launcher icons
├── build.gradle                # Project-level Gradle configuration
├── settings.gradle             # Gradle settings
└── gradle.properties           # Gradle properties
```

## 🚀 How to Build the APK

### Option 1: GitHub Actions (Recommended)
1. Push or upload this repository to **GitHub**.
2. Go to the **Actions** tab in your repository.
3. Wait for the automated build workflow to complete (green checkmark).
4. Click on the completed workflow run and download the generated APK from the **Artifacts** section.

### Option 2: Android Studio
1. Clone or download this repository.
2. Open **Android Studio** and select **Open**, then choose the project root folder.
3. Wait for **Gradle Sync** to finish.
4. Go to **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
5. Once built, locate the APK in `app/build/outputs/apk/debug/`.

## 📱 Installation
1. Transfer the generated `.apk` file to your Android device.
2. Tap the file to install (you may need to enable **Install from Unknown Sources** in your device settings).