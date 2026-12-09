from pathlib import Path

# server.py
p1 = Path("server.py")
lines1 = p1.read_text(encoding="utf-8").splitlines(keepends=True)

def insert_cookie_args(lines, func_name):
    fidx = next(i for i, x in enumerate(lines) if x.startswith("def " + func_name + "("))
    cidx = next(
        i for i, x in enumerate(lines[fidx:], start=fidx)
        if "--no-playlist" in x
    )
    indent = lines[cidx][: len(lines[cidx]) - len(lines[cidx].lstrip())]
    lines[cidx + 1:cidx + 1] = [indent + "*cookie_args(),\n"]

insert_cookie_args(lines1, "stream_video")
insert_cookie_args(lines1, "media_merged")
p1.write_text("".join(lines1), encoding="utf-8")

# chapters.py
p2 = Path("chapters.py")
lines2 = p2.read_text(encoding="utf-8").splitlines(keepends=True)

def insert_duration_cookie(lines, func_name):
    fidx = next(i for i, x in enumerate(lines) if x.startswith("def " + func_name + "("))
    cidx = next(
        i for i, x in enumerate(lines[fidx:], start=fidx)
        if "--no-playlist" in x
    )
    indent = lines[cidx][: len(lines[cidx]) - len(lines[cidx].lstrip())]
    lines[cidx + 1:cidx + 1] = [
        indent + "*([\"--cookies\", COOKIE] if os.path.exists(COOKIE) else []),\n"
    ]

def insert_download_proxy(lines, func_name):
    fidx = next(i for i, x in enumerate(lines) if x.startswith("def " + func_name + "("))
    cidx = next(
        i for i, x in enumerate(lines[fidx:], start=fidx)
        if "--no-playlist" in x
    )
    indent = lines[cidx][: len(lines[cidx]) - len(lines[cidx].lstrip())]
    lines[cidx + 1:cidx + 1] = [
        indent + "\"--proxy\", \"socks5://127.0.0.1:40000\",\n"
    ]

insert_duration_cookie(lines2, "_video_duration")
insert_download_proxy(lines2, "_download_audio")
p2.write_text("".join(lines2), encoding="utf-8")
print("BATCH2 PATCH OK")
