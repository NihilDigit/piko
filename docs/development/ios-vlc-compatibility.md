# VLC playback on iOS

Piko uses the same playback controls on iPhone and iPad. For local files and original-quality video streams (both `PikoMediaProxy` loopback and `https` direct fallback), the player tries VLC first for MKV, WebM, AVI, WMV, FLV, RM, RMVB and VOB. For other videos on these paths, it can retry once with VLC if AVFoundation reports a supported format or decoder error. Network and sign-in failures do not trigger a switch.

AVPlayer handles native container streams, MPEG-TS transcodes and audio files. During VLC playback you can resume, seek, change speed or volume, and select audio tracks and embedded subtitles. Automatic picture-in-picture, external subtitles, aspect ratio switching, rotation and cropping are unavailable with VLC.

## Building the app

The iOS app bundles MobileVLCKit 3.7.3 and COPYING.txt. The preparation script verifies the archive's SHA-256 digest and checks for arm64 device and simulator slices. The framework adds to the app size. Review notices and source distribution requirements for bundled dependencies before shipping a binary.

## What was tested

The [iPhone simulator run](https://github.com/lj487/piko/actions/runs/50472585395) played a multi-track MKV from disk and through PikoMediaProxy using an in-memory source. It checked video output, playback progress, pause, seek, resume, track selection and decoder release. The iOS checks did not cover iPad, physical devices or a live PikPak account.

The VLC wrapper and SDK preparation script are adapted from the Viewer player in lj487/piko.
