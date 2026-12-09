from pathlib import Path

p = Path("stage2_comment.py")
s = p.read_text(encoding="utf-8")

if "WARP_SOCKS = " not in s:
    all2 = s.splitlines(keepends=True)
    imp_idx = next(i for i, x in enumerate(all2) if x.strip() == "import subprocess")
    consts = [
        "\n",
        "WARP_SOCKS = \"socks5://127.0.0.1:40000\"\n",
        "COOKIE_FILE = \"\"\n",
        "try:\n",
        "    import os\n",
        "    COOKIE_FILE = os.environ.get(\"COOKIE_FILE\", \"\")\n",
        "except Exception:\n",
        "    COOKIE_FILE = \"\"\n",
    ]
    all2[imp_idx + 1:imp_idx + 1] = consts
    s = "".join(all2)

all2 = s.splitlines(keepends=True)
func_start = next(i for i, x in enumerate(all2) if x.strip() == "def get_pinned_comment(vid):")
func_end = next(
    i for i, x in enumerate(all2[func_start:], start=func_start)
    if "return comments[0].get(" in x
)

new_func = '''def get_pinned_comment(vid):
    try:
        cmd = [
            "/opt/myapi/venv/bin/yt-dlp",
            "--proxy", WARP_SOCKS,
            "--get-comments", "--no-download",
            "--print", "%(comments)j",
            "--extractor-args",
            "youtube:comment_sort=top;max_comments=20,all,0,all",
        ]
        if COOKIE_FILE:
            cmd += ["--cookies", COOKIE_FILE]
        cmd.append("https://www.youtube.com/watch?v=" + vid)
        result = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            timeout=30
        )
        comments = json.loads(result.stdout or "[]")
        if not comments:
            return ""
        for item in comments:
            if item.get("is_pinned"):
                return item.get("text", "")
        return comments[0].get("text", "")
    except Exception:
        return ""

'''
all2[func_start:func_end + 1] = [new_func]
s = "".join(all2)

p.write_text(s, encoding="utf-8")
print("STAGE2 PATCH OK")
