from pathlib import Path

p = Path.home() / "myplayer/app/src/main/java/com/example/myplayer/YouTubeChapters.kt"
s = p.read_text(encoding="utf-8")

old_pattern = '''    private val PATTERN = Pattern.compile(
        "^(\\\\d{1,2}:)?\\\\d{1,2}:\\\\d{2}\\\\s*[-–—:]?\\\\s*(.+)$",
        Pattern.MULTILINE
    )'''

new_pattern = '''    private val PATTERN = Pattern.compile(
        "^\\\\s*(?:[-*•·]\\\\s*)?\\\\[?((?:\\\\d{1,3}:)?\\\\d{1,2}:\\\\d{2})\\\\]?\\\\s*(?:[-–—:·|]\\\\s*)?(.+)$",
        Pattern.MULTILINE
    )'''

if old_pattern in s:
    s = s.replace(old_pattern, new_pattern, 1)

old_parse = '''            val timePart = trimmed.substring(0, m.group().indexOf(' ') + 1).trim()
                .takeWhile { it.isDigit() || it == ':' }
            val ms = parseTimestamp(timePart) ?: continue
            val title = trimmed.substringAfter(timePart).trim()
                .trimStart('-', '–', '—', ':', ' ')
                .trim()'''

new_parse = '''            val timePart = m.group(1)
            val ms = parseTimestamp(timePart) ?: continue
            val title = m.group(2).trim()
                .trimStart('-', '–', '—', ':', '·', '|', ' ')
                .trim()'''

if old_parse in s:
    s = s.replace(old_parse, new_parse, 1)

p.write_text(s, encoding="utf-8")
print("CHAPTERS REGEX PATCH OK")
