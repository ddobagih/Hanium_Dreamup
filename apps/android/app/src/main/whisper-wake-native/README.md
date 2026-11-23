# Native JNI repair build

This repair retains whisper.cpp revision `2eeeba56e9edd762b4b38467bab96c2517163158`, the Korean model, VAD, all wake matching/cancellation gates and server STT. It replaces the unsafe transcript `NewStringUTF` call with strict ordinary-UTF-8 decoding followed by length-bearing JNI `NewString` (UTF-16). Malformed transcripts are rejected as fixed typed exceptions, not repaired into usable recognition.

Use `build_verified_native.py` instead of invoking CMake against an unpatched upstream checkout. The script requires a **fresh** extracted upstream archive, validates its pinned SHA256 and every upstream regular file, applies the two narrow text-boundary changes, and builds with NDK 28.2.13676358, Android API 26, arm64-v8a and two workers. Run Python without `-O` (checks intentionally use assertions).

```
python build_verified_native.py --archive <whisper-pinned.tar.gz> --upstream <fresh-extracted-whisper.cpp-revision> --ndk <NDK-28.2.13676358> --cmake-bin <CMake-3.22.1-bin> --output <owned-build-directory>
```

Official archive: `https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/2eeeba56e9edd762b4b38467bab96c2517163158`

Pinned archive SHA256: `089b898aa83b24a8321e0fd554eeb0967fb03dd687e27f6374c72d3363b5b429`.

The script writes the exact applied upstream patch and native provenance. The extension exposes the actual segment std::string length; token text is appended by std::string length rather than C-string length so an embedded NUL cannot discard its suffix. Decoder sampling, token selection, model weights and VAD parameters are unchanged. All segment bytes are copied while the context mutex is held and only then decoded as one bounded transcript, preserving multibyte sequences split between segments.

The checked-in arm64 library and `verifyWhisperWakeAssets` Gradle pin must agree. The same gate also requires the genuine x86_64 library and its independently compiled SHA256; no recognizer or capability override is used. Rebuild it with the same command plus `--abi x86_64` against a fresh archive extraction. That profile uses Android API 26, NDK 28.2.13676358, explicit 16KiB ELF LOAD alignment, static Whisper/GGML/C++ runtime and baseline x86-64 instructions (no host-native/AVX/FMA/F16C/BMI2/AMX requirement). The original arm64 library is preserved byte-for-byte, not rebuilt. Provenance records the chosen ABI, exact commands and bridge/builder/CMake hashes. No synthetic boundary-fixture code is linked into either production library. Do not bypass asset/dependency verification to use a rebuilt binary. Release/strip differences must be compared through merged -> stripped -> packaged library provenance, not mistaken for a source hash mismatch.

The dedicated emulator regression is outside production code: actual wakeprobe.cpp executes under real ART `-Xcheck:jni`, while Whisper effect functions return synthetic segment bytes. It is not an acoustic recognition or phone acceptance test. No synthetic segment provider or test JNI entry point is shipped in the normal library.
