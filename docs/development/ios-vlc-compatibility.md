# iOS VLC compatibility playback (draft)

This contribution is based on upstream main at a136658f3f69c0f02fe7a092049e5da22067c553. It deliberately retains the shared Compose player and original AVPlayer integration, without importing Viewer, organization, or desktop changes.

## Scope
- MobileVLCKit 3.7.3, obtained from the official pinned, SHA-256-verified archive.
- Local files and original-quality cloud streams through the existing loopback proxy.
- Prefer compatibility decoding for legacy containers; retry once for selected AVFoundation format/decoder failures. Transcoded and direct cloud URLs remain on the native route.
- Shared controls, audio and embedded subtitle selection, rate, volume, position and bounded startup/seek recovery.
- Native AVPlayer remains available for other files. Automatic native PiP is disabled while VLC is active.

## Review / validation required
This draft needs device validation before requesting merge:
- Run iOS native tests and signed/unsigned device archive; verify framework slices and embedded dependencies.
- Exercise MKV, WebM, AVI, WMV, RM/RMVB, VOB, MP4/HEVC; both local and remote; seek while playing and paused, resume, switch episodes, close during preparation, and end of file.
- Check cloud range/authorization failures, no duplicated audio, timeout and proxy lifetime.
- Verify renderer resizing, audio-only mode, AirPlay, rotation/aspect and PiP behavior. VLC-specific crop/rotation, external subtitle loading, manual engine selection and VLC-specific AI PCM decoding are not implemented in this draft.
- Review MobileVLCKit and bundled dependency distribution obligations (including source availability, notices and any licensing terms) before publishing a binary. Including COPYING alone is not a determination of compliance.
- Do not log loopback access tokens or signed CDN URLs.

Derived from lj487/piko's Viewer compatibility work (VlcPlayback.swift and SDK preparation); new adapter is intentionally isolated from Viewer UI.

## Automated simulator smoke test

The iOS native workflow also runs the real IosPlaybackBackend on a synthetic multi-track MKV, first from disk and then through PikoMediaProxy with an in-memory source. It asserts decoded video dimensions, advancing clock, initial resume, paused forward seek, backward seek, audio/subtitle selection and release. Success requires both case markers and the final PASS marker. This does not test a real PikPak account, hardware device, or every legacy codec. Pushes to the fork validation branch use the pinned SDK and focus on IosVlcPolicyTest before building and launching the host. Remove the fork-only push trigger and branch conditions before upstream review.
