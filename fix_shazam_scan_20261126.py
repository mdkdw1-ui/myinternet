from pathlib import Path

p = Path("title_first.py")
s = p.read_text(encoding="utf-8")

old = '''            for ch in unresolved[:6]:
                start = ch["startMs"] / 1000.0
                end = min(duration, start + 30.0)
                if end - start < 15.0:
                    continue
                hit = recognize_segment(audio_path, start, end)
                if hit and hit.get("title"):'''

new = '''            for ch in unresolved[:6]:
                base = ch["startMs"] / 1000.0
                hit = None
                for offset in (0.0, 10.0, 20.0, 30.0, 45.0, 60.0):
                    start = base + offset
                    end = min(duration, start + 25.0)
                    if end - start < 15.0:
                        continue
                    hit = recognize_segment(audio_path, start, end)
                    if hit and hit.get("title"):
                        p.log(
                            vid,
                            "TF SHAZAM HIT at="
                            + str(int(start))
                            + " offset="
                            + str(int(offset))
                        )
                        break
                if hit and hit.get("title"):'''

if old in s:
    s = s.replace(old, new, 1)
    p.write_text(s, encoding="utf-8")
    print("SHAZAM SCAN PATCH OK")
else:
    print("SHAZAM TARGET NOT FOUND")
