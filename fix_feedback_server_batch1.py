from pathlib import Path

q = chr(39)

# title_first.py
p1 = Path("title_first.py")
lines = p1.read_text(encoding="utf-8").splitlines(keepends=True)

start = next(i for i, x in enumerate(lines) if x.strip() == "vad_wav = None")
while_idx = next(i for i, x in enumerate(lines) if x.strip() == "while offset < duration:")

new_setup = [
    "    vad_speech_ts = None\n",
    "    try:\n",
    "        vad_wav = read_audio(str(audio), sampling_rate=16000)\n",
    "        vad_model = load_silero_vad()\n",
    "        vad_speech_ts = get_speech_timestamps(\n",
    "            vad_wav, vad_model, sampling_rate=16000, return_seconds=True\n",
    "        )\n",
    "        del vad_wav, vad_model\n",
    "    except Exception:\n",
    "        vad_speech_ts = None\n",
    "\n",
]
lines[start:while_idx] = new_setup

while_idx = next(i for i, x in enumerate(lines) if x.strip() == "while offset < duration:")
len_idx = next(
    i for i, x in enumerate(lines[while_idx:], start=while_idx)
    if x.strip() == "length = min(90, duration-offset)"
)
pass_idx = next(
    i for i, x in enumerate(lines[len_idx:], start=len_idx)
    if x.strip().startswith("pass")
)

new_inner = [
    "        if vad_speech_ts:\n",
    "            speech = [\n",
    "                t for t in vad_speech_ts\n",
    "                if t[\"end\"] > offset and t[\"start\"] < min(duration, offset + 90)\n",
    "            ]\n",
    "            if speech:\n",
    "                offset = max(offset, float(speech[0][\"start\"]))\n",
    "        length = min(90, duration - offset)\n",
    "        if length <= 0:\n",
    "            break\n",
]
lines[len_idx:pass_idx + 1] = new_inner

s = "".join(lines)

old_desc = "timestamps = description_chapters"
desc_idxs = [i for i, x in enumerate(s.splitlines(keepends=True)) if old_desc in x]
if not desc_idxs:
    raise RuntimeError("description timestamp line not found")
run_desc_idx = desc_idxs[-1]

pinned_insert = [
    "                        if not timestamps:\n",
    "                            p_chaps = pinned_comment_chapters(vid, duration or 36000)\n",
    "                            if p_chaps:\n",
    "                                timestamps = [\n",
    "                                    {\n",
    "                                        \"startMs\": ch[\"startMs\"],\n",
    "                                        \"title\": ch[\"title\"]\n",
    "                                    }\n",
    "                                    for ch in p_chaps\n",
    "                                ]\n",
    "                                source = \"pinned-comment\"\n",
]
all_lines = s.splitlines(keepends=True)
all_lines[run_desc_idx + 1:run_desc_idx + 1] = pinned_insert
s = "".join(all_lines)

old_complete = "ch.get(" + q + "titleSource" + q + ") == " + q + "whisper+search" + q
new_complete = "ch.get(\"titleSource\") in (\"whisper+search\", \"shazam\", \"pinned-comment\")"
if s.count(old_complete) != 2:
    raise RuntimeError("complete condition count=" + str(s.count(old_complete)))
s = s.replace(old_complete, new_complete, 2)

old_all = "complete = all("
if s.count(old_all) != 2:
    raise RuntimeError("complete all count=" + str(s.count(old_all)))
s = s.replace(old_all, "complete = bool(chapters) and all(", 2)

old_title = "ch[\"title\"] = hit[\"title\"]"
new_title = (
    "artist = (hit.get(\"artist\") or \"\").strip()\n"
    "                    ch[\"title\"] = (artist + \" - \" + hit[\"title\"]) if artist else hit[\"title\"]"
)
if s.count(old_title) != 1:
    raise RuntimeError("shazam title count=" + str(s.count(old_title)))
s = s.replace(old_title, new_title, 1)

p1.write_text(s, encoding="utf-8")

# stage2_comment.py
p2 = Path("stage2_comment.py")
s2 = p2.read_text(encoding="utf-8")

if "WARP_SOCKS = " not in s2:
    all2 = s2.splitlines(keepends=True)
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
    s2 = "".join(all2)

all2 = s2.splitlines(keepends=True)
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
s2 = "".join(all2)

p2.write_text(s2, encoding="utf-8")
print("PATCH OK")
