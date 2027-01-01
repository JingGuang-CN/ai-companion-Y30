# -*- coding: utf-8 -*-
"""【已废弃 / 仅手动调试】桌面端 tts 插件已改为本机常驻 Python worker（plugins/tts/genie_worker.py），不再使用 HTTP 服务端。
本脚本仅留作手动起 FastAPI /tts 服务调试用。
本机 Genie-TTS 服务端启动器（旧 HTTP 方式）。

与旧的 `_download/start_genie_server.py` 的差别：
- 适配本机 Python 3.13 里装的 genie_tts 2.0.2：只认 Chinese / English / Japanese，
  不再接受旧的 "Hybrid-Chinese-English"（会 ValueError: Unknown language）；
- /tts 流式返回的是 32kHz mono 16bit 裸 PCM（不是带头的 WAV，desktop-next 的 audio.mjs 会自动补 WAV 头）。

资源沿用现成资产：
  DATA  = D:\\ai-companion-Y10\\app\\src-tauri\\assets\\plugins\\genie-tts\\assets\\genie-data
  MODEL = D:\\ai-companion-k70\\ai-companion-k70\\src-tauri\\assets\\genie-tts\\yuki
  REF   = D:\\ai-companion-k70\\ai-companion-k70\\src-tauri\\assets\\genie-tts\\reference\\yuki_high.wav

用法（用装了 genie_tts 的解释器）：
  "D:\\JingGuang\\AppData\\Local\\Programs\\Python\\Python313\\python.exe" scripts/genie-local-server.py --host 0.0.0.0 --port 8000
"""
import argparse
import os
import sys

Y10 = r"D:\ai-companion-Y10\app\src-tauri\assets\plugins\genie-tts"
DATA = os.path.join(Y10, "assets", "genie-data")
MODEL = r"D:\ai-companion-k70\ai-companion-k70\src-tauri\assets\genie-tts\yuki"
REF = r"D:\ai-companion-k70\ai-companion-k70\src-tauri\assets\genie-tts\reference\yuki_high.wav"
REF_TEXT = "娜塔莎姐姐说，克拉拉也是医生呢，是机器伙伴的医生"

CHARACTER = "YUKI"
# 本机 genie_tts 2.0.2 的合法取值只有 Chinese / English / Japanese（yuki 是中文为主，选 Chinese）
LANGUAGE = "Chinese"

os.environ["GENIE_DATA_DIR"] = DATA
os.environ["HUBERT_MODEL_DIR"] = os.path.join(DATA, "chinese-hubert-base")
os.environ["SV_MODEL"] = os.path.join(DATA, "speaker_encoder.onnx")
os.environ["Chinese_G2P_DIR"] = os.path.join(DATA, "G2P", "ChineseG2P")
os.environ["English_G2P_DIR"] = os.path.join(DATA, "G2P", "EnglishG2P")
os.environ["GENIE_MODEL_DIR"] = MODEL
os.environ["GENIE_REFERENCE_AUDIO"] = REF
os.environ["GENIE_CHARACTER"] = CHARACTER
os.environ["GENIE_LANGUAGE"] = LANGUAGE
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

import genie_tts as genie  # noqa: E402


def warmup():
    print("[warmup] load_character ...", flush=True)
    genie.load_character(character_name=CHARACTER, onnx_model_dir=MODEL, language=LANGUAGE)
    print("[warmup] set_reference_audio ...", flush=True)
    genie.set_reference_audio(character_name=CHARACTER, audio_path=REF, audio_text=REF_TEXT)
    print("[warmup] done.", flush=True)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("--port", type=int, default=8000)
    p.add_argument("--no-warmup", action="store_true", help="跳过启动预热（首个请求自己 load_character）")
    args = p.parse_args()
    if not args.no_warmup:
        warmup()
    print(f"[start] Genie-TTS server on http://{args.host}:{args.port}  language={LANGUAGE}", flush=True)
    genie.start_server(host=args.host, port=args.port, workers=1)


if __name__ == "__main__":
    main()
