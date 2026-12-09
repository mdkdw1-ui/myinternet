from pathlib import Path

p = Path("chapters.py")
lines = p.read_text(encoding="utf-8").splitlines(keepends=True)

fidx = next(i for i, x in enumerate(lines) if x.startswith("def _extract_bounds_segment("))
cidx = next(
    i for i, x in enumerate(lines[fidx:], start=fidx)
    if '"--no-playlist", "--no-progress",' in x
)
indent = lines[cidx][: len(lines[cidx]) - len(lines[cidx].lstrip())]

insert = [
    indent + "\"--proxy\", \"socks5://127.0.0.1:40000\",\n",
    indent + "*([\"--cookies\", COOKIE] if os.path.exists(COOKIE) else []),\n",
]
lines[cidx + 1:cidx + 1] = insert

p.write_text("".join(lines), encoding="utf-8")
print("BOUNDS PATCH OK")
