from pathlib import Path

p = Path.home() / "myplayer/app/src/main/java/com/example/myplayer/AudioPlayerActivity.kt"
s = p.read_text(encoding="utf-8")

old = '''        seekBar.setOnLongClickListener {
            showChapterBottomSheet()
            true
        }'''

new = '''        val chapterGesture = android.view.GestureDetector(
            this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onLongPress(e: android.view.MotionEvent) {
                    showChapterBottomSheet()
                }
            }
        )
        seekBar.setOnTouchListener { _, event ->
            chapterGesture.onTouchEvent(event)
            false
        }'''

if old in s:
    s = s.replace(old, new, 1)
    p.write_text(s, encoding="utf-8")
    print("SEEKBAR LONGPRESS PATCH OK")
else:
    print("SEEKBAR TARGET NOT FOUND")
