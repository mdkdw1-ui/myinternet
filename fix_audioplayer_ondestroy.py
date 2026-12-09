from pathlib import Path
import re

p = Path("app/src/main/java/com/example/myplayer/AudioPlayerActivity.kt")
s = p.read_text(encoding="utf-8")

pat = re.compile(
    r"try \{\s*\n\s*bgScope\.launch \{\s*\n\s*try \{\s*\n\s*copyDiagToDownload\(\)\s*\n\s*\} catch \(e: Exception\) \{\s*\n\s*android\.util\.Log\.e\(\\\"AudioPlayer\\\", \\\"copyDiag err\\\", e\)\s*\n\s*\}\s*\n\s*\}\s*\n\s*\} catch \(e: Exception\) \{\s*\n\s*android\.util\.Log\.e\(\"AudioPlayer\", \"copyDiag err\", e\)\s*\n\s*\}"
)

replacement = '''bgScope.launch {
            try {
                copyDiagToDownload()
            } catch (e: Exception) {
                android.util.Log.e("AudioPlayer", "copyDiag err", e)
            }
        }'''

s, n = pat.subn(replacement, s, count=1)
assert n == 1, "onDestroy broken block not found: " + str(n)

p.write_text(s, encoding="utf-8")
print("FIX OK")
