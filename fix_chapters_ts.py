from pathlib import Path

p = Path("chapters.py")
s = p.read_text(encoding="utf-8")

old1 = '        JOBS[job_id] = {"status": status, **kwargs}'
new1 = '        JOBS[job_id] = {"status": status, "_ts": time.time(), **kwargs}'

old2 = '''        FIX_JOBS[job_id] = {
            "status": "queued",
            "result": None,
            "error": None,
            "_request_v3": data,
        }'''

new2 = '''        FIX_JOBS[job_id] = {
            "status": "queued",
            "result": None,
            "error": None,
            "_ts": time.time(),
            "_request_v3": data,
        }'''

assert s.count(old1) == 1, "old1 count=" + str(s.count(old1))
assert s.count(old2) == 1, "old2 count=" + str(s.count(old2))

s = s.replace(old1, new1, 1)
s = s.replace(old2, new2, 1)

p.write_text(s, encoding="utf-8")
print("PATCH OK")
