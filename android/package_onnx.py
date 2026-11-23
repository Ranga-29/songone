"""Stage ONNX Runtime Android AAR and Allosaurus CTC model assets."""

import argparse
import shutil
import urllib.request
from pathlib import Path
from zipfile import ZipFile

ORT_AAR_URL = (
    "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/"
    "onnxruntime-android/1.32.0/onnxruntime-android-1.32.0.aar"
)
MODEL_URL = "https://huggingface.co/allan-valin/allosaurus-onnx/resolve/main/model.onnx"
VOCAB_URL = "https://huggingface.co/allan-valin/allosaurus-onnx/resolve/main/vocab.json"
ABIS = ("arm64-v8a", "x86_64")


def ensure_cached(cache_dir: Path) -> tuple[Path, Path, Path]:
    cache_dir.mkdir(parents=True, exist_ok=True)
    aar = cache_dir / "onnxruntime-android-1.32.0.aar"
    model = cache_dir / "allosaurus.onnx"
    vocab = cache_dir / "vocab.json"
    if not aar.is_file():
        urllib.request.urlretrieve(ORT_AAR_URL, aar)
    if not model.is_file():
        urllib.request.urlretrieve(MODEL_URL, model)
    if not vocab.is_file():
        urllib.request.urlretrieve(VOCAB_URL, vocab)
    return aar, model, vocab


def stage_onnx(cache_dir: Path, stage_dir: Path) -> None:
    aar, model, vocab = ensure_cached(cache_dir)
    jar_out = stage_dir / "onnxruntime.jar"
    with ZipFile(aar) as zf:
        jar_out.write_bytes(zf.read("classes.jar"))
        for abi in ABIS:
            prefix = f"jni/{abi}/"
            lib_dir = stage_dir / "payload" / "lib" / abi
            lib_dir.mkdir(parents=True, exist_ok=True)
            for name in zf.namelist():
                if name.startswith(prefix) and name.endswith(".so"):
                    (lib_dir / Path(name).name).write_bytes(zf.read(name))
    ctc_dir = stage_dir / "assets" / "ctc"
    ctc_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(model, ctc_dir / "allosaurus.onnx")
    shutil.copy2(vocab, ctc_dir / "vocab.json")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("cache", type=Path)
    parser.add_argument("--stage", type=Path, required=True)
    args = parser.parse_args()
    stage_onnx(args.cache, args.stage)


if __name__ == "__main__":
    main()
