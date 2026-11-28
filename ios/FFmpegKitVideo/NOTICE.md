Sticker Fiesta uses the upstream FFmpegKit Video 8.1.3 dynamic XCFrameworks without
modification. The pinned binary release includes the license notices for FFmpeg,
FFmpegKit, libvpx, libwebp and the other libraries in each framework.

- [Framework release and checksums](https://github.com/sk3llo/ffmpeg_kit_flutter/releases/tag/8.1.3-video)
- [Corresponding source and build scripts at the release tag](https://github.com/sk3llo/ffmpeg_kit_flutter/tree/8.1.3-video)
- [FFmpegKit LGPL 3.0 license](https://github.com/sk3llo/ffmpeg_kit_flutter/blob/8.1.3-video/LICENSE)
- [FFmpeg source at the 8.1.3 tag](https://github.com/FFmpeg/FFmpeg/tree/n8.1.3)

The Xcode project can be rebuilt with an interface-compatible replacement for
these libraries by using the replacement framework URLs and checksums in the
local Swift package.
