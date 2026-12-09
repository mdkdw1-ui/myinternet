from pathlib import Path
import re

p = Path("app/src/main/java/com/example/myplayer/AudioPlayerActivity.kt")
s = p.read_text(encoding="utf-8")

# 1) 실제 재생 URI를 useUrl로 통일
pat1 = re.compile(
    r"(val mediaItem = MediaItem\.Builder\(\)\s*\n\s*\.setUri\()url(\)\s*\n\s*\.setMediaId\(videoId\))"
)
s, n1 = pat1.subn(r"\1useUrl\2", s, count=1)

# 2) 챕터 제목 표시 중 메타데이터 갱신 시 원제목 덮어쓰기 방지
pat2 = re.compile(
    r"(val artist = currentArtist\.ifBlank \{ currentChannel \}\s*\n\s*val metadata = MediaMetadata\.Builder\(\)\s*\n\s*\.setTitle\()currentTitle(\))"
)
s, n2 = pat2.subn(
    r"\1if (isShowingChapterTitle && lastShownChapterTitle.isNotBlank()) lastShownChapterTitle else currentTitle\2",
    s,
    count=1,
)

# 3) 빈 챕터 직접 분석: duration 0 대신 metadata duration 사용, 중복 제출 방지
pat3 = re.compile(
    r"(ServerChapterApi\.analyze\(\s*\n\s*this@AudioPlayerActivity,\s*\n\s*videoId,\s*\n\s*mediaController\?\.currentMediaItem\?\.localConfiguration\?\.uri\?\.toString\(\) \?: \"\",\s*\n\s*)0L(\s*\n\s*\))"
)
s, n3 = pat3.subn(r"\1duration * 1000L\2", s, count=1)

# 4) onDestroy 동기 파일 복사 -> 백그라운드 실행
pat4 = re.compile(
    r"(try \{\s*\n\s*)copyDiagToDownload\(\)(\s*\n\s*\} catch \(e: Exception\) \{\s*\n\s*android\.util\.Log\.e\(\"AudioPlayer\", \"copyDiag err\", e\)\s*\n\s*\})"
)
s, n4 = pat4.subn(r"\1bgScope.launch {\n            try {\n                copyDiagToDownload()\n            } catch (e: Exception) {\n                android.util.Log.e(\"AudioPlayer\", \"copyDiag err\", e)\n            }\n        }\2", s, count=1)

assert n1 == 1, "setUri(useUrl) patch failed: " + str(n1)
assert n2 == 1, "chapter title patch failed: " + str(n2)
assert n3 == 1, "analyze duration patch failed: " + str(n3)
assert n4 == 1, "onDestroy patch failed: " + str(n4)

p.write_text(s, encoding="utf-8")
print("PATCH OK")
