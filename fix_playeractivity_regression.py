from pathlib import Path

p = Path("app/src/main/java/com/example/myplayer/PlayerActivity.kt")
s = p.read_text(encoding="utf-8")

old1 = '''        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            // (NewPipe 비디오 POT 로직 제거됨 - 서버 병합 재생 사용)
            // ★★★ 1순위: 서버 프록시 병합 재생 (WARP 우회)
            if (playServerMerged(videoId, title, channel, thumb, startPosMs)) {'''

new1 = '''        progress.visibility = View.VISIBLE

        // 서버 병합 재생/로컬 추출 공통: 설명 및 챕터 로드
        lifecycleScope.launch {
            try {
                val (desc, _) = YouTubeStream.fetchMetadata(videoId)
                if (videoId != currentVideoId) return@launch

                currentDescription = desc

                runOnUiThread {
                    val tvDescription = findViewById<TextView>(R.id.tvDescription)

                    if (desc.isNotBlank()) {
                        val cleanDesc = try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                Html.fromHtml(desc, Html.FROM_HTML_MODE_LEGACY).toString()
                            } else {
                                @Suppress("DEPRECATION")
                                Html.fromHtml(desc).toString()
                            }
                        } catch (e: Exception) {
                            desc
                        }.replace(Regex("\\\\s+"), " ").trim()

                        tvDescription.text = cleanDesc
                        makeTimestampsClickable(tvDescription, cleanDesc)
                        renderChapters(desc)
                    } else {
                        tvDescription.text = "(설명 없음)"
                        renderChapters("")
                    }
                }
            } catch (e: Exception) {
                vdiag("fetchMetadata err: ${e.message}")
            }
        }

        lifecycleScope.launch {
            // (NewPipe 비디오 POT 로직 제거됨 - 서버 병합 재생 사용)
            // ★★★ 1순위: 서버 프록시 병합 재생 (WARP 우회)
            if (playServerMerged(videoId, title, channel, thumb, startPosMs)) {'''

old2 = '''        // 업데이트 루프
        val updateRunnable = object : Runnable {
            override fun run() {
                try {
                    val p = playerView.player
                    if (p != null && !isSeeking) {
                        val pos = p.currentPosition
                        val dur = p.duration
                        if (dur > 0) {
                            sb.progress = (pos * 1000 / dur).toInt()
                            tvPos?.text = fmtTime(pos)
                            tvDur?.text = fmtTime(dur)
                        }
                    }
                } catch (_: Exception) {}
                mainHandler.postDelayed(this, 500)
            }
        }
        mainHandler.post(updateRunnable)'''

new2 = '''        // 업데이트 루프
        updateSeekRunnable?.let { mainHandler.removeCallbacks(it) }

        val runnable = object : Runnable {
            override fun run() {
                try {
                    val p = playerView.player
                    if (p != null && !isSeeking) {
                        val pos = p.currentPosition
                        val dur = p.duration
                        if (dur > 0) {
                            sb.progress = (pos * 1000 / dur).toInt()
                            tvPos?.text = fmtTime(pos)
                            tvDur?.text = fmtTime(dur)
                        }
                    }
                } catch (_: Exception) {}
                mainHandler.postDelayed(this, 500)
            }
        }

        updateSeekRunnable = runnable
        mainHandler.post(runnable)'''

assert s.count(old1) == 1, "old1 count=" + str(s.count(old1))
assert s.count(old2) == 1, "old2 count=" + str(s.count(old2))

s = s.replace(old1, new1, 1)
s = s.replace(old2, new2, 1)

p.write_text(s, encoding="utf-8")
print("PATCH OK")
