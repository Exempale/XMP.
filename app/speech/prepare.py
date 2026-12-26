"""Build the bundled offline recognizer. Run automatically before Android preBuild."""
import hashlib
from pathlib import Path
import subprocess
import sys
import zipfile

src = Path(__file__).resolve().parent
base = src.parent / "build/speech"
assets = base / "assets"
assets.mkdir(parents=True, exist_ok=True)
sdk = Path(sys.argv[1])
bin_dir = sdk / "cmake/3.22.1/bin"
ndk = sdk / "ndk/27.2.12479018"

def fetch(path, url, sha):
    if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != sha:
        subprocess.run(["curl", "-fsSL", "--retry", "3", "-o", str(path), url], check=True)
        if hashlib.sha256(path.read_bytes()).hexdigest() != sha:
            raise ValueError(f"Checksum mismatch: {path}")

archive = base / "whisper.zip"
fetch(archive, "https://codeload.github.com/ggml-org/whisper.cpp/zip/refs/tags/v1.7.6",
      "8c579f4468fc23ddd64092ca9d8f3933d831a358ae9b7fcc09b43d9496a020c5")
engine = base / "whisper.cpp-1.7.6"
if not (base / "extracted-1.7.6").exists():
    with zipfile.ZipFile(archive) as z:
        z.extractall(base)
    (base / "extracted-1.7.6").touch()
# Upstream 1.7.6 logs a size_t as long on 32-bit Android.
cpp = engine / "src/whisper.cpp"
before = cpp.read_bytes()
after = before.replace(b"alignment heads masks size = %ld B", b"alignment heads masks size = %zu B")
if before != after:
    cpp.write_bytes(after)
fetch(assets / "whisper.bin", "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin",
      "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7")
(assets / "whisper-license.txt").write_bytes((engine / "LICENSE").read_bytes())
(assets / "whisper-model-license.txt").write_bytes((src / "whisper-model-license.txt").read_bytes())
for abi in ("arm64-v8a", "armeabi-v7a", "x86_64", "x86"):
    build = base / ("static-" + abi)
    cmake = str(bin_dir / "cmake")
    ninja = bin_dir / ("ninja.exe" if sys.platform == "win32" else "ninja")
    subprocess.run([cmake, "-S", str(src), "-B", str(build), "-G", "Ninja",
        f"-DCMAKE_MAKE_PROGRAM={ninja.as_posix()}",
        f"-DCMAKE_TOOLCHAIN_FILE={ndk.as_posix()}/build/cmake/android.toolchain.cmake",
        f"-DWHISPER_DIR={engine.as_posix()}", "-DANDROID_PLATFORM=android-26",
        f"-DANDROID_ABI={abi}", "-DGGML_CCACHE=OFF", "-DBUILD_SHARED_LIBS=OFF", "-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release",
        f"-DCMAKE_LIBRARY_OUTPUT_DIRECTORY={base.as_posix()}/libs/{abi}"], check=True)
    subprocess.run([cmake, "--build", str(build), "--target", "xmpvoice", "-j", "5"], check=True)
    strip = next((ndk / "toolchains/llvm/prebuilt").glob(
        "*/bin/llvm-strip.exe" if sys.platform == "win32" else "*/bin/llvm-strip"))
    subprocess.run([str(strip), "--strip-unneeded", str(base / "libs" / abi / "libxmpvoice.so")], check=True)
