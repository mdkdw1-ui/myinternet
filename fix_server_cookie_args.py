from pathlib import Path

p = Path("server.py")
s = p.read_text(encoding="utf-8")

old = "cmd = [YTDLP, '--proxy'"
new = "cmd = [YTDLP, *cookie_args(), '--proxy'"

count = s.count(old)
assert count == 6, "expected 6 occurrences, found " + str(count)

s = s.replace(old, new)
p.write_text(s, encoding="utf-8")
print("PATCH OK:", count)
