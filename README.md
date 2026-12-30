<p align="center">
  <h1 align="center">expo-image-and-video-compressor</h1>
</p>

<p align="center">
  <b>The only Expo-native video & image compressor with full hardware acceleration.</b><br/>
  H.264 & HEVC encoding powered by MediaCodec (Android) and VideoToolbox (iOS).<br/>
  No FFmpeg. No config plugins. No ejecting. Just install and compress.
</p>

<p align="center">
  <a href="https://www.npmjs.com/package/expo-image-and-video-compressor"><img src="https://img.shields.io/npm/v/expo-image-and-video-compressor.svg?style=flat-square" alt="npm version" /></a>
  <a href="https://www.npmjs.com/package/expo-image-and-video-compressor"><img src="https://img.shields.io/npm/dm/expo-image-and-video-compressor.svg?style=flat-square" alt="npm downloads" /></a>
  <a href="https://github.com/faeizfurqan17/expo-image-and-video-compressor"><img src="https://img.shields.io/github/stars/faeizfurqan17/expo-image-and-video-compressor?style=flat-square" alt="GitHub stars" /></a>
  <a href="https://github.com/faeizfurqan17/expo-image-and-video-compressor/blob/main/LICENSE"><img src="https://img.shields.io/npm/l/expo-image-and-video-compressor.svg?style=flat-square" alt="license" /></a>
  <img src="https://img.shields.io/badge/platforms-iOS%20%7C%20Android-brightgreen?style=flat-square" alt="platforms" />
  <img src="https://img.shields.io/badge/Expo%20SDK-51%2B-blue?style=flat-square" alt="expo sdk" />
</p>

---

## Table of Contents

- [Why This Package?](#why-this-package)
- [Benchmarks](#benchmarks)
- [Upgrading to v2.0.0](#upgrading-to-v200)
- [Installation](#installation)
- [Quick Start](#quick-start)
- [API Reference](#api-reference)
  - [compress()](#compressfileurl-options-onprogress)
  - [compressImage()](#compressimagefileurl-options)
  - [cancel()](#canceluuid)
  - [getMetadata()](#getmetadatafileurl)
  - [activateBackgroundTask()](#activatebackgroundtaskonexpired)
  - [deactivateBackgroundTask()](#deactivatebackgroundtask)
- [Advanced Usage](#advanced-usage)
- [Features](#features)
- [Platform Support](#platform-support)
- [Contributing](#contributing)
- [License](#license)

---

## Why This Package?

Most React Native compression libraries either depend on FFmpeg (adding ~9 MB to your APK), require config plugins and ejecting, or only handle images. This package is built as a **true Expo Module** — it plugs directly into the Expo module system with zero native setup.

| Feature | This package | react-native-compressor | expo-image-manipulator |
|---------|:---:|:---:|:---:|
| True Expo Module (no config plugin) | **Yes** | No | Yes |
| Video compression | **H.264 + HEVC** | H.264 only | No |
| Image compression | **Yes** | Yes | Resize only |
| Hardware-accelerated video | **Yes** | Yes | No |
| Adjustable frame rate (`fps`) | **Yes** | No | No |
| Reports damaged or half-downloaded videos | **Yes** | iOS only | No |
| HEVC / H.265 support | **Yes** | No | No |
| Zero config in managed workflow | **Yes** | No | Yes |
| Speed presets (ultrafast / fast / balanced) | **Yes** | No | No |
| Real-time progress callbacks | **Yes** | Yes | No |
| Mid-flight cancellation | **Yes** | Yes | No |
| iOS background task support | **Yes** | Yes | No |
| EXIF metadata preservation | **Yes** | Yes | No |
| Audio pass-through (no re-encode) | **Yes** | Android only | No |

---

## Benchmarks

### Compared to react-native-compressor

<img src="https://raw.githubusercontent.com/faeizfurqan17/expo-image-and-video-compressor/main/docs/images/speed.png" alt="Bar chart of the time to compress a 10 second video on iOS and Android with this package and react-native-compressor. The numbers are in the table below." width="800" />

Both packages compressed the same 10 second videos to 720p with a target of 1.5 Mbps. [VMAF](https://github.com/Netflix/vmaf) scores how close a video looks to the original, up to 100.

| Test | Time, this package | Time, react-native-compressor | VMAF, this package | VMAF, react-native-compressor |
|------|:---:|:---:|:---:|:---:|
| iOS, 4K 30 fps | **3.4 s** | 3.8 s | **98.1** | 97.6 |
| iOS, 1080p 60 to 30 fps | **1.9 s** | 2.2 s | **98.8** | 98.3 |
| iOS, 1080p 30 fps | 1.3 s | **1.2 s** | **96.0** | 95.9 |
| Android, 4K 30 fps | **4.7 s** | 5.3 s | 98.1 | 98.1 |
| Android, 1080p 60 fps | **5.4 s** | 6.4 s | 94.3 | 94.3 |
| Android, 1080p 30 fps | **2.8 s** | 3.0 s | 93.1 | 93.1 |

### Compared to version 1.0.2

<img src="https://raw.githubusercontent.com/faeizfurqan17/expo-image-and-video-compressor/main/docs/images/quality.png" alt="Bar chart of iOS video quality with default settings. 4K source: 90.6, before 88.3. 1080p 60 fps source: 78.1, before 68.2. 1080p 30 fps source: 83.8, before 82.6." width="800" />

<details>
<summary>How this was measured</summary>

- Version 2.0.0 of this package and version 2.0.6 of react-native-compressor, in the same release build on Expo SDK 58.
- iPhone 17 Pro simulator (iOS 26.1) and Pixel 9 Pro emulator (Android 16), on the same Mac. The emulator has no hardware encoder, so its times are for software encoding. **Expect different times on real devices.**
- Times are the median of 3 runs, with the two packages taking turns.
- Frame rates were matched, because the defaults differ: with 60 fps videos, react-native-compressor outputs 30 fps on iOS and 60 fps on Android, this package 60 fps on iOS and 30 fps on Android.

</details>

---

## Upgrading to v2.0.0

```bash
npm install expo-image-and-video-compressor@latest
```

No code changes are needed, and Expo SDK 51 and later are still supported. Since this is a new major version, `npm update` will not install it on its own. Rebuild your app after installing, since the native code has changed.

**Fixed**

- **iOS, Expo SDK 56+:** `maxSize`, `bitrate`, `maxWidth`, `maxHeight` and `progressDivider` were ignored and always used their default.
- **iOS:** compressed images lost the camera make, model and exposure info.
- **iOS:** an empty or invalid URI crashed the app. It now rejects the promise.
- **Android:** videos below 500 kbps failed, as did videos with an audio format that MP4 files can't contain (PCM, Opus, ...). These are now converted to AAC.
- **Android:** async functions of other Expo modules were blocked while a video was compressed.
- **Android:** `progressDivider` had no effect.
- Damaged and partially downloaded videos were returned as a shortened "success". They now reject the promise.
- `maxWidth` and `maxHeight` are both respected for images. Previously, only the longer side was limited.

**Improved**

- **iOS:** faster 4K compression, better quality at the same bitrate, and AAC audio is copied without re-encoding.
- **iOS:** images are only encoded once, so they no longer lose quality twice.
- **Android:** compressed videos can start playing before they are fully downloaded.
- **Android:** if a hardware decoder fails, the software decoder is tried. If an encoder rejects the settings, simpler ones are tried.
- New `fps` option.

---

## Installation

```bash
npx expo install expo-image-and-video-compressor
```

Or with npm / yarn:

```bash
npm install expo-image-and-video-compressor
# or
yarn add expo-image-and-video-compressor
```

**Requirements:**
- Expo SDK 51 or later
- `expo-modules-core` (included with Expo SDK)
- Works in both **managed** and **bare** workflows — no ejecting required

---

## Quick Start

### Compress a Video

```ts
import { compress } from 'expo-image-and-video-compressor';

const result = await compress(videoUri, {
  bitrate: 2_500_000,   // 2.5 Mbps
  maxSize: 1080,         // Scale down to 1080p
  codec: 'h264',         // or 'hevc' for ~40% smaller output
  speed: 'ultrafast',    // Fastest encoding
}, (progress) => {
  console.log(`Compressing: ${Math.round(progress * 100)}%`);
});

console.log('Compressed file:', result);
```

### Compress an Image

```ts
import { compressImage } from 'expo-image-and-video-compressor';

const result = await compressImage(imageUri, {
  maxWidth: 1080,
  maxHeight: 1920,
  quality: 0.8,          // JPEG quality (0.0 - 1.0)
  output: 'jpg',         // or 'png'
});

console.log('Compressed image:', result);
```

### Cancel an In-Progress Compression

```ts
import { compress, cancel } from 'expo-image-and-video-compressor';

let cancellationId: string;

const promise = compress(videoUri, {
  getCancellationId: (id) => {
    cancellationId = id;
  },
});

// User taps "Cancel"
cancel(cancellationId);
```

### Get Video Metadata

```ts
import { getMetadata } from 'expo-image-and-video-compressor';

const meta = await getMetadata(videoUri);
console.log(meta);
// { width: 1920, height: 1080, duration: 30.5, size: 89400000, bitrate: 23000000, extension: 'mp4' }
```

### Background Compression (iOS)

```ts
import { compress, activateBackgroundTask, deactivateBackgroundTask } from 'expo-image-and-video-compressor';

// Keep compression alive when app goes to background
await activateBackgroundTask(() => {
  console.log('Background time is about to expire');
});

const result = await compress(largeVideoUri);

deactivateBackgroundTask();
```

---

## API Reference

### `compress(fileUrl, options?, onProgress?)`

Compresses a video file using the device's hardware encoder.

**Parameters:**

| Parameter | Type | Description |
|-----------|------|-------------|
| `fileUrl` | `string` | File URI of the source video |
| `options` | `CompressOptions` | Compression configuration (see below) |
| `onProgress` | `(progress: number) => void` | Progress callback, value ranges from `0.0` to `1.0` |

**Options:**

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `bitrate` | `number` | Auto | Target bitrate in bits per second. Auto-calculated from resolution when omitted. |
| `maxSize` | `number` | `1080` | Maximum output dimension (width or height) in pixels. Aspect ratio is preserved. |
| `codec` | `'h264' \| 'hevc'` | `'h264'` | Output video codec. HEVC produces ~40% smaller files but requires a device with an HEVC encoder. |
| `speed` | `'ultrafast' \| 'fast' \| 'balanced'` | `'ultrafast'` | Encoding speed preset. Faster = larger file, slower = better compression ratio. |
| `fps` | `number` | `30` on Android, `60` on iOS | Maximum output frame rate. Frames are dropped if the source is faster, never added. |
| `minimumFileSizeForCompress` | `number` | `0` | Return the source file as it is if it is not larger than this value, **in megabytes**. |
| `getCancellationId` | `(id: string) => void` | — | Callback that receives a unique ID. Pass this ID to `cancel()` to abort compression. |
| `progressDivider` | `number` | `0` | Throttle progress events. `0` = report every 1%, `5` = report every 5%. |

**Returns:** `Promise<string>` — File URI of the compressed video.

---

### `compressImage(fileUrl, options?)`

Compresses an image file with resize and quality control. Preserves EXIF metadata and handles orientation automatically.

**Parameters:**

| Parameter | Type | Description |
|-----------|------|-------------|
| `fileUrl` | `string` | File URI or base64 string of the source image |
| `options` | `ImageCompressOptions` | Compression configuration (see below) |

**Options:**

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `maxWidth` | `number` | `1280` | Maximum output width in pixels. Image is scaled proportionally. |
| `maxHeight` | `number` | `1280` | Maximum output height in pixels. Image is scaled proportionally. |
| `quality` | `number` | `0.8` | JPEG compression quality (`0.0` - `1.0`). Ignored when output is `'png'`. |
| `output` | `'jpg' \| 'png'` | `'jpg'` | Output image format. |
| `input` | `'uri' \| 'base64'` | `'uri'` | Input type — pass `'base64'` if `fileUrl` is a base64-encoded string. |

**Returns:** `Promise<string>` — File URI of the compressed image. Returns the original URI if compression does not reduce file size.

---

### `cancel(uuid)`

Cancels an in-progress compression.

| Parameter | Type | Description |
|-----------|------|-------------|
| `uuid` | `string` | The cancellation ID received via the `getCancellationId` callback |

---

### `getMetadata(fileUrl)`

Retrieves metadata for a video file.

| Parameter | Type | Description |
|-----------|------|-------------|
| `fileUrl` | `string` | File URI of the video |

**Returns:** `Promise<VideoMetadata>`

```ts
interface VideoMetadata {
  width: number;       // Video width in pixels
  height: number;      // Video height in pixels
  duration: number;    // Duration in seconds
  size: number;        // File size in bytes
  bitrate?: number;    // Bitrate in bps
  extension: string;   // File extension (e.g. 'mp4')
}
```

---

### `activateBackgroundTask(onExpired?)`

Activates an iOS background task to keep compression running when the app is moved to the background.

| Parameter | Type | Description |
|-----------|------|-------------|
| `onExpired` | `() => void` | Optional callback invoked when background time is about to expire |

**Returns:** `Promise<string>` — Background task identifier.

> **Note:** This is an iOS-only feature. On Android, compression continues in the background by default.

---

### `deactivateBackgroundTask()`

Ends the iOS background task. Call this after compression completes.

**Returns:** `Promise<void>`

---

## Advanced Usage

### HEVC for Smaller Files

HEVC (H.265) produces approximately **40% smaller files** at the same visual quality compared to H.264. Use it when targeting modern devices:

```ts
const result = await compress(videoUri, {
  codec: 'hevc',
  maxSize: 1080,
  speed: 'fast',
});
```

> **Compatibility:** nearly all modern devices have an HEVC encoder. On Android devices without one, the promise is rejected.

### Compress Before Upload

A common pattern for chat apps and social media:

```ts
import { compress, compressImage, getMetadata } from 'expo-image-and-video-compressor';

async function prepareForUpload(uri: string, type: 'video' | 'image') {
  if (type === 'video') {
    const meta = await getMetadata(uri);
    console.log(`Original: ${(meta.size / 1_000_000).toFixed(1)} MB`);

    const compressed = await compress(uri, {
      bitrate: 2_500_000,
      maxSize: 720,
      codec: 'hevc',
    }, (p) => updateProgressBar(p));

    const newMeta = await getMetadata(compressed);
    console.log(`Compressed: ${(newMeta.size / 1_000_000).toFixed(1)} MB`);
    return compressed;
  }

  return compressImage(uri, {
    maxWidth: 1080,
    maxHeight: 1080,
    quality: 0.7,
  });
}
```

### Skip Small Files

Avoid unnecessary compression on files that are already small:

```ts
const result = await compress(videoUri, {
  minimumFileSizeForCompress: 5, // Skip if 5 MB or smaller
});
```

---

## Features

| Feature | Description |
|---------|-------------|
| **H.264 & HEVC encoding** | Hardware-accelerated video encoding via platform APIs |
| **Image compression** | JPEG and PNG compression with resize and quality control |
| **Frame dropping** | Drops frames for high-fps sources to reduce output size. Adjustable with `fps` |
| **Auto-scaling** | Respects aspect ratio — set `maxSize` and let the encoder handle the rest |
| **Orientation handling** | Correctly preserves portrait and landscape orientation for both images and video |
| **EXIF preservation** | Copies metadata from source to compressed images |
| **Audio pass-through** | Copies AAC audio without re-encoding — no quality loss. Other formats are converted to AAC |
| **Progress tracking** | Real-time progress callbacks from `0.0` to `1.0` |
| **Cancellation** | Cancel any compression mid-flight with a single function call |
| **Background support** | iOS background task API keeps compression alive when the app is backgrounded |

---

## Platform Support

| Feature | iOS | Android |
|---------|:---:|:-------:|
| H.264 compression | iOS 15.1+ | API 23+ |
| HEVC compression | iOS 15.1+ | API 23+, if the device has an HEVC encoder |
| Image compression | iOS 15.1+ | API 23+ |
| Progress tracking | Yes | Yes |
| Cancellation | Yes | Yes |
| Background task | Yes | Native support |

---

## Contributing

Contributions, issues, and feature requests are welcome. See [CONTRIBUTING.md](CONTRIBUTING.md) for details.

---

## License

[MIT](LICENSE)
