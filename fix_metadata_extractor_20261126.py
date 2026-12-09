from pathlib import Path

for name in ("server.py", "chapters.py"):
    p = Path(name)
    s = p.read_text(encoding="utf-8")
    before = s
    s = s.replace(
        "'--extractor-args', 'youtube:skip=hls,dash;player_skip=configs,js',\n",
        ""
    )
    s = s.replace(
        '"--extractor-args", "youtube:skip=hls,dash;player_skip=configs,js",\n',
        ""
    )
    if s != before:
        p.write_text(s, encoding="utf-8")
        print(name, "PATCHED")
    else:
        print(name, "NO CHANGE")
