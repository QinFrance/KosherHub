"""Tie the deployed HTML entry point to the exact WebAssembly loader it was built with."""

import hashlib
import re
import sys
from pathlib import Path


def prepare_pages(directory: Path) -> None:
    entry = directory / "index.html"
    loader = directory / "kosherhub.js"
    loader_bytes = loader.read_bytes()
    wasm_files = set(re.findall(rb"[0-9a-f]{20}\.wasm", loader_bytes))
    if not wasm_files:
        raise ValueError("The loader does not reference any WebAssembly assets.")
    for name in sorted(wasm_files):
        asset = directory / name.decode("ascii")
        with asset.open("rb") as stream:
            if stream.read(4) != b"\0asm":
                raise ValueError(f"Invalid WebAssembly asset: {asset.name}")

    version = hashlib.sha256(loader_bytes).hexdigest()[:20]
    published_loader = f"kosherhub.{version}.js"
    html = entry.read_text(encoding="utf-8")
    script = re.compile(r'(<script src=")kosherhub(?:\.[0-9a-f]{20})?\.js("></script>)')
    html, count = script.subn(lambda match: match[1] + published_loader + match[2], html)
    if count != 1:
        raise ValueError("The page must reference exactly one JHub loader.")

    (directory / published_loader).write_bytes(loader_bytes)
    entry.write_text(html, encoding="utf-8")
    (directory / ".nojekyll").touch()
    for source_map in directory.rglob("*.map"):
        source_map.unlink()
    print(f"Published {published_loader} with {len(wasm_files)} verified WebAssembly assets.")


if __name__ == "__main__":
    prepare_pages(Path(sys.argv[1]))
