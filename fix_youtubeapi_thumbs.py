from pathlib import Path

p = Path("app/src/main/java/com/example/myplayer/YouTubeApiHelper.kt")
lines = p.read_text(encoding="utf-8").splitlines(keepends=True)

# 284번 줄: Invidious authorThumbnails 배열 파싱
idx1 = 283
old1 = lines[idx1].strip()
assert old1 == 'thumbnail = v.optString("authorThumbnails", ""),', "line 284 mismatch: " + old1

lines[idx1] = '''                        thumbnail = normalizeThumb(
                            v.optJSONArray("authorThumbnails")
                                ?.optJSONObject(0)
                                ?.optString("url", "") ?: "",
                            id
                        ),
'''

# 450번 줄: Piped 채널 영상 썸네일 normalize
idx2 = 449
old2 = lines[idx2].strip()
assert old2 == 'thumbnail = v.optString("thumbnail", ""),', "line 450 mismatch: " + old2

lines[idx2] = '                        thumbnail = normalizeThumb(v.optString("thumbnail", ""), id),\n'

p.write_text("".join(lines), encoding="utf-8")
print("PATCH OK")
