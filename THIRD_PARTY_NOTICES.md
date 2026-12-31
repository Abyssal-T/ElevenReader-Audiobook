# Third-party notices

## FFmpegKit Maintained Android runtime

This project bundles the audio flavor of FFmpegKit Maintained:

- Maven coordinate: dev.ffmpegkit-maintained:ffmpeg-kit-audio:8.1.9
- Source and license: https://github.com/ffmpegkit-maintained/ffmpeg-kit
- License: GNU Lesser General Public License, version 3.0 (LGPL-3.0)
- License text: https://www.gnu.org/licenses/lgpl-3.0.html

The build extracts the AAR's Android JNI libraries and packages them with the Morphe patch. During patching, the native libraries are added to the target APK's ABI-specific lib directories. If the AAR supplies its THIRD-PARTY-NOTICES.txt asset, the patch also copies it into assets/ffmpegkit/THIRD-PARTY-NOTICES.txt in the patched APK.

FFmpeg and its bundled dependencies may carry additional notices or license terms. The upstream FFmpegKit source repository and the AAR's third-party notice file are the authoritative references for those components.

The ElevenReader Audiobook patch's own source license remains GPL-3.0; this notice applies to the bundled FFmpegKit runtime and does not replace the license of this project.
