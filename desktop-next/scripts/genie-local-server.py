# -*- coding: utf-8 -*-
"""Legacy manual HTTP debugging server. The desktop voice plugin uses genie_worker.py directly."""
import argparse
import os
import sys

Y10 = r"D:\ai-companion-Y10\app\src-tauri\assets\plugins\genie-tts"
DATA = os.path.join(Y10, "assets", "genie-data")
MODEL = r"D:\ai-companion-k70\ai-companion-k70\src-tauri\assets\genie-tts\yuki"
REF = r"D:\ai-companion-k70\ai-companion-k70\src-tauri\assets\genie-tts\reference\yuki_high.wav"
REF_TEXT = "娜塔莎姐姐说，克拉拉也是医生呢，是机器伙伴的医生"

CHARACTER = "YUKI"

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
