from pathlib import Path
import re

p = Path("app/src/main/java/com/example/myplayer/PlaybackService.kt")
s = p.read_text(encoding="utf-8")

pat = re.compile(
    r"(override fun onPlaybackStateChanged\(playbackState: Int\) \{\s*\n\s*if \(playbackState == Player\.STATE_ENDED\) \{\s*\n\s*val p = exoPlayer\s*\n)"
)

replacement = r"""\1
                if (autoNextDisabled) {
                    Log.d("PlaybackService", "STATE_ENDED but autoNextDisabled -> stop")
                    return
                }
"""

s, n = pat.subn(replacement, s, count=1)
assert n == 1, "onPlaybackStateChanged target not found: " + str(n)

p.write_text(s, encoding="utf-8")
print("PATCH OK")
