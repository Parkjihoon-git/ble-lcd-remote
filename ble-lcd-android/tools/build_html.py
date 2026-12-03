"""web/index.src.html(원본) → app/src/main/assets/index.html(앱에 들어가는 파일)

구형 휴대폰(Android 7 등)의 오래된 WebView에서도 동작하도록
첫 번째 <script>의 최신 문법(?. ?? ... 등)을 esbuild로 옛 문법(chrome55)으로 바꿔 넣는다.
화면을 고칠 때는 web/index.src.html 을 고치고 이 스크립트를 실행:  python tools/build_html.py
(필요: Node.js — npx esbuild 를 자동으로 내려받아 사용)
"""
import os, re, subprocess, sys
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "web", "index.src.html")
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "index.html")
TARGET = "chrome55"   # Android 7.0 초기 WebView 근처 (async/await 지원 시작)

html = open(SRC, encoding="utf-8").read()
m = re.search(r"<script>(.*?)</script>", html, re.S)
r = subprocess.run(["npx", "--yes", "esbuild@0.28.2", "--loader=js", f"--target={TARGET}", "--charset=utf8"],
                   input=m.group(1), capture_output=True, text=True, encoding="utf-8", shell=(os.name == "nt"))
if r.returncode != 0:
    sys.exit("esbuild 실패:\n" + r.stderr)
out = html[:m.start(1)] + "\n/* 자동 생성: web/index.src.html 에서 tools/build_html.py 로 변환 (" + TARGET + ") */\n" + r.stdout + html[m.end(1):]
open(OUT, "w", encoding="utf-8").write(out)
print("만듦:", OUT)
