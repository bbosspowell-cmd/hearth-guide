# Hearth Files

A free file manager for Android TV and phones, made for the remote and for touch. No ads, no account, no tracking.
Works on Android TV and Google TV with Android 8 or newer.

## Install it on the TV

1. On the TV, install **Downloader** (by AFTVnews, free) from the Play Store.
2. Open Downloader and enter the address of `HearthFiles.apk`.
3. If the TV asks, allow Downloader to install unknown apps, then choose Install.
4. Open Hearth Files, choose **Allow access**, then **Allow**.

You can also put `HearthFiles.apk` on a USB stick and open it with any file app already on the TV.

## What it does

- Browse the TV, USB drives and SD cards. Copy, move, rename, delete, zip and extract, one file or many.
- A recycle bin on every drive, so a delete can be undone.
- Photos, videos, music, documents and app installers gathered from every drive, plus search.
- Plays video and music with subtitles, and remembers your place. Shows photos, slideshows, PDFs and text.
- **Send files**: scan a code with your phone to send or fetch files over Wi-Fi.
- **Network**: open shared folders on a computer or NAS (SMB 2 and 3).
- **Online storage** (optional): Google Drive, Google Cloud Storage and Amazon S3.
- See your biggest files, uninstall apps, and save a copy of an app's installer.

On a phone, **Share** sends files to Google Drive, email and other apps with no setup.

Hold **OK** on a file (press and hold on a phone), or press Menu, to see everything you can do with it.

## Connect online storage

### Google Drive (free)

Hearth Files can only see files it uploaded itself, not the rest of your Drive.

1. On a computer, open <https://console.cloud.google.com> and create a project.
2. Search for **Google Drive API** and choose Enable.
3. Open **Google Auth Platform**, fill in the app name and your email, and choose External. Under **Audience**, choose **Publish app**. If you skip this, Google signs the TV out every 7 days.
4. Under **Clients**, create a client of type **TVs and Limited Input devices**, then download its JSON file.
5. For the TV, use **Send files** to put that file on it. Keep its name, which starts with `client_secret`. On a phone, you pick the file inside the app.
6. In the app, choose **Online storage**, **Connect**, **Google Drive**, and enter the code shown on your phone.

After it's connected you can delete the JSON file.

### Amazon S3 (paid by use)

Create a bucket, and an access key limited to that one bucket. Then choose **Online storage**, **Connect**, **Amazon S3**.
Amazon Photos doesn't let other apps in, so it can't be added.

### Google Cloud Storage (paid by use)

Create a bucket, then an HMAC key under Cloud Storage, Settings, Interoperability.

## Good to know

- On Android 8 to 10, Android itself may not let apps write to USB drives.
- Android hides the `Android/data` folder from all file apps on Android 11 and newer.
- Drives formatted as FAT32 can't hold files over 4 GB. exFAT can.
- Send files uses plain HTTP protected by a PIN, so use it on your home network only.

## Build it

Needs JDK 17 or newer and the Android SDK.

    gradle testDebugUnitTest assembleRelease

To sign it, put `hearth-files.jks` and `keystore.properties` in this folder. They're left out of Git on purpose:
anyone who has them could make a fake update. An update only installs over the old version if it's signed with the same key.

Some tests need a server and are skipped without one: `HEARTH_SMB` (see `SmbTest`) and `HEARTH_S3` (see `CloudTest`).
Add `-Dshots=/some/folder` to save screenshots of each screen.

Icons are from Material Design Icons (Apache 2.0). Uses AndroidX, Media3, ZXing (Apache 2.0) and jcifs-ng (LGPL 2.1).
