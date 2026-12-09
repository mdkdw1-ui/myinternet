from pathlib import Path
import re

base = Path.home() / "myplayer/app/src/main/java/com/example/myplayer"

# AudioPlayerActivity.kt
p = base / "AudioPlayerActivity.kt"
s = p.read_text(encoding="utf-8")

if "private var titleOverride" not in s:
    s = s.replace(
        "    private val titleUpdateReceiver",
        "    private var titleOverride: String? = null\n\n    private val titleUpdateReceiver",
        1
    )

old_receiver = '''val t = intent.getStringExtra("title") ?: return
            runOnUiThread {
                findViewById<android.widget.TextView>(R.id.tvTitle)?.text = t
                updateChapterMetadataAudioQuiet(t)
            }'''

new_receiver = '''val t = intent.getStringExtra("title") ?: return
            titleOverride = t
            runOnUiThread {
                findViewById<android.widget.TextView>(R.id.tvTitle)?.text = t
                updateChapterMetadataAudioQuiet(t)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (titleOverride == t) {
                        findViewById<android.widget.TextView>(R.id.tvTitle)?.text = t
                    }
                }, 1200L)
            }'''

if old_receiver in s:
    s = s.replace(old_receiver, new_receiver, 1)

old_dur = '''val dur = mediaController?.duration ?: 0L
        if (dur <= 0L) return'''

new_dur = '''var dur = mediaController?.duration ?: 0L
        if (dur <= 0L) {
            dur = (groqChapters.lastOrNull()?.startMs ?: 0L) + 60_000L
            if (dur <= 0L) return
            diag("duration fallback 사용: $dur")
        }'''

if old_dur in s:
    s = s.replace(old_dur, new_dur, 1)

p.write_text(s, encoding="utf-8")

# YouTubeSearch.kt
p = base / "YouTubeSearch.kt"
s = p.read_text(encoding="utf-8")

s = s.replace(
    "val result = youTubeApiSearch(query, null)",
    "val result = youTubeApiSearch(query, null, filter)",
    1
)

s = s.replace(
    "private fun youTubeApiSearch(query: String, continuation: String?): SearchPage {",
    "private fun youTubeApiSearch(query: String, continuation: String?, filter: SearchFilter? = null): SearchPage {",
    1
)

old_query = '''put("query", query)
                }'''

new_query = '''put("query", query)
                    if (filter != null) {
                        put("params", buildFilterParams(filter))
                    }
                }'''

if old_query in s:
    s = s.replace(old_query, new_query, 1)

p.write_text(s, encoding="utf-8")

# YouTubeApiHelper.kt
p = base / "YouTubeApiHelper.kt"
s = p.read_text(encoding="utf-8")

start = s.find("suspend fun searchVideosPage(")
end = s.find("suspend fun searchChannels(", start)
if start >= 0 and end > start:
    region = s[start:end]
    region = region.replace("for (inst in PIPED)", "for (inst in livePiped)")
    region = region.replace("for (inst in INVIDIOUS)", "for (inst in liveInvidious)")
    s = s[:start] + region + s[end:]

helper = '''private fun bestAuthorThumb(v: org.json.JSONObject, id: String): String {
    val arr = v.optJSONArray("authorThumbnails") ?: return ""
    var best = ""
    for (i in 0 until arr.length()) {
        val u = arr.optJSONObject(i)?.optString("url", "") ?: ""
        if (u.isBlank()) continue
        if (u.contains("maxres") || u.contains("s800")) return normalizeThumb(u, id)
        if (best.isBlank()) best = u
    }
    return normalizeThumb(best, id)
}

'''

if "private fun bestAuthorThumb(" not in s:
    idx = s.find("suspend fun searchChannels(")
    if idx >= 0:
        s = s[:idx] + helper + s[idx:]

pattern = r'thumbnail = normalizeThumb\(\s*v\.optJSONArray\("authorThumbnails"\)\s*\?\.\s*optJSONObject\(0\)\s*\?\.\s*optString\("url", ""\)\s*\?: "",\s*id\s*\)'
replacement = "thumbnail = bestAuthorThumb(v, id)"
s, n = re.subn(pattern, replacement, s)
print("author thumbnail replacements:", n)

p.write_text(s, encoding="utf-8")
print("ANDROID FEEDBACK PATCH OK")
