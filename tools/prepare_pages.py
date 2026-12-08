"""Version and preload the exact startup assets used by the Pages build."""

import hashlib
import re
import sys
from pathlib import Path


def prepare_pages(directory: Path) -> None:
    entry = directory / "index.html"
    loader = directory / "kosherhub.js"
    loader_bytes = loader.read_bytes()
    wasm_files = sorted({match.decode("ascii") for match in re.findall(rb"[0-9a-f]{20}\.wasm", loader_bytes)})
    if not wasm_files:
        raise ValueError("The loader does not reference any WebAssembly assets.")
    for name in wasm_files:
        asset = directory / name
        with asset.open("rb") as stream:
            if stream.read(4) != b"\0asm":
                raise ValueError(f"Invalid WebAssembly asset: {asset.name}")

    version = hashlib.sha256(loader_bytes).hexdigest()[:20]
    published_loader = f"kosherhub.{version}.js"
    html = entry.read_text(encoding="utf-8")
    script = re.compile(r'(<script defer src=")kosherhub(?:\.[0-9a-f]{20})?\.js("></script>)')
    html, count = script.subn(lambda match: match[1] + published_loader + match[2], html)
    if count != 1:
        raise ValueError("The page must reference exactly one JHub loader.")

    start = "<!-- Startup preloads -->"
    end = "<!-- End startup preloads -->"
    assets = ["catalog.json", *wasm_files]
    preloads = [f'<link rel="preload" href="{asset}" as="fetch" crossorigin>' for asset in assets]
    block = re.compile(f"{start}.*?{end}", re.DOTALL)
    html, count = block.subn("\n".join([start, *preloads, end]), html)
    if count != 1:
        raise ValueError("The page must contain exactly one startup preload block.")
    html = html.replace(" data-local-preview>", " data-local-preview hidden>")

    # Pages serves .txt inline, while .md links can trigger a download.
    for section in ("phones", "roms", "guides", "tools", "apps"):
        markdown = f"{section}.md"
        plaintext = f"{section}.txt"
        (directory / plaintext).write_bytes((directory / markdown).read_bytes())
        html = html.replace(f'href="{markdown}"', f'href="{plaintext}"')

    (directory / published_loader).write_bytes(loader_bytes)
    entry.write_text(html, encoding="utf-8")
    (directory / ".nojekyll").touch()
    for source_map in directory.rglob("*.map"):
        source_map.unlink()
    print(f"Published {published_loader} with {len(wasm_files)} verified WebAssembly assets.")


if __name__ == "__main__":
    prepare_pages(Path(sys.argv[1]))
