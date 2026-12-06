# Gallery Organizer

Gallery Organizer is an Android application (built with Jetpack Compose and Material 3) that helps you organize photos into folders using Gemini AI vision models.

## Features

- **BYOK (Bring Your Own Key)**: Securely store your own Gemini API key on-device using Android `EncryptedSharedPreferences`.
- **SAF Folder Picker**: Select source and destination folders via the Android Storage Access Framework (`DocumentFile`) with persistent URI permissions.
- **Auto & Custom Categorization**:
  - **Auto Mode**: Automatically discovers or generates appropriate category folders based on image content.
  - **Custom Mode**: Categorize images into a user-defined list of target folders.
- **Batching & Rate Limiting**: Processes images in configurable batches with built-in rate limiting and retry handling for API requests.
- **Accept / Reject Staging Workflow**: Review AI-suggested folder assignments in a staging view and accept or reject changes before any files are moved.

## Building with GitHub Actions

This repository includes a GitHub Actions workflow (`.github/workflows/build-apk.yml`) that runs unit tests and builds both debug and unsigned release APKs on `push` (to `main` or `master`), `pull_request`, or `workflow_dispatch`.

1. Push your changes or trigger the **Build Android APK** workflow from the **Actions** tab in GitHub.
2. Once the workflow completes, download the APK artifacts from the workflow run summary:
   - `gallery-organizer-debug-apk` (`app-debug.apk`)
   - `gallery-organizer-release-unsigned-apk` (`app-release-unsigned.apk`)
