from pathlib import Path

p = Path.home() / "myplayer/app/src/main/java/com/example/myplayer/PlayerActivity.kt"
s = p.read_text(encoding="utf-8")

old = '''            if (ok) {
                saveHistory(videoId, title, channel, thumb, startPosMs)
                currentVideoId = videoId
                currentTitle = title
                currentChannel = channel
                currentThumb = thumb
            }
            ok'''

new = '''            if (ok) {
                saveHistory(videoId, title, channel, thumb, startPosMs)
                currentVideoId = videoId
                currentTitle = title
                currentChannel = channel
                currentThumb = thumb

                withContext(Dispatchers.Main) {
                    loadSponsorSegments(videoId)
                    startPreviewWatcher()

                    summaryCard.visibility = View.VISIBLE
                    tvSummaryBadge.text = "AI 요약 · 탭해서 생성"
                    tvSummary.text = "탭하면 Gemini가 자막을 요약합니다."
                    summaryCard.setOnClickListener {
                        summaryCard.setOnClickListener(null)
                        buildSummary(videoId, title, currentDescription)
                    }
                }
            }
            ok'''

if old in s:
    s = s.replace(old, new, 1)
    p.write_text(s, encoding="utf-8")
    print("PLAYER MERGED PATCH OK")
else:
    print("TARGET NOT FOUND")
