# -*- coding: utf-8 -*-
"""Persistent Genie-TTS worker. Read JSON-line commands from stdin and reserve stdout for protocol responses."""
import argparse
import gc
import json
import os
import sys
import time
import traceback


def _dist_version(name):
    try:
        from importlib.metadata import version

        return version(name)
    except Exception:
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--genie-data", default=os.environ.get("GENIE_DATA_DIR") or os.environ.get("YORUPRISM_GENIE_DATA_DIR") or "")
    args = ap.parse_args()

    proto_out = sys.stdout
    try:
        proto_out.reconfigure(encoding="utf-8", line_buffering=True)
    except Exception:
        pass

    sys.stdout = sys.stderr

    def emit(obj):
        try:
            proto_out.write(json.dumps(obj, ensure_ascii=False) + "\n")
            proto_out.flush()
        except Exception:
            pass

    t0 = time.time()
    data_dir = (args.genie_data or "").strip()
    if not data_dir:
        emit({"event": "boot_error", "stage": "args", "error": "缺少 GenieData 目录（--genie-data）"})
        return
    if not os.path.isdir(data_dir):
        emit({"event": "boot_error", "stage": "args", "error": f"GenieData 目录不存在：{data_dir}"})
        return


    os.environ["GENIE_DATA_DIR"] = data_dir
    os.environ["HUBERT_MODEL_DIR"] = os.path.join(data_dir, "chinese-hubert-base")
    os.environ["SV_MODEL"] = os.path.join(data_dir, "speaker_encoder.onnx")
    os.environ["Chinese_G2P_DIR"] = os.path.join(data_dir, "G2P", "ChineseG2P")
    os.environ["English_G2P_DIR"] = os.path.join(data_dir, "G2P", "EnglishG2P")


    try:
        import onnxruntime  # noqa: F401
    except Exception as e:  # noqa: BLE001
        emit({"event": "boot_error", "stage": "onnxruntime", "error": f"import onnxruntime 失败：{e}"})
        return


    try:
        import genie_tts as genie
    except Exception as e:  # noqa: BLE001
        emit({"event": "boot_error", "stage": "genie_tts", "error": f"import genie_tts 失败：{e}"})
        return

    emit(
        {
            "event": "ready",
            "python": sys.version.split()[0],
            "genie_tts": getattr(genie, "__version__", None) or _dist_version("genie-tts"),
            "onnxruntime": getattr(onnxruntime, "__version__", "?"),
            "genieDataDir": data_dir,
            "prewarmMs": int((time.time() - t0) * 1000),
        }
    )

    current = None

    def _safe(label, fn):
        try:
            fn()
        except Exception as e:  # noqa: BLE001
            print(f"[worker] {label} 警告：{e}", file=sys.stderr, flush=True)

    def _unload(character):
        _safe("stop", lambda: genie.stop())
        _safe("unload_character", lambda: genie.unload_character(character_name=character))
        _safe("clear_reference_audio_cache", lambda: genie.clear_reference_audio_cache())
        gc.collect()

    def handle(req):
        nonlocal current
        cmd = req.get("cmd")

        if cmd == "ping":
            return {"pong": True, "loaded": current}

        if cmd == "shutdown":
            return {"bye": True}

        if cmd == "load":
            e = req.get("engine") or {}
            character = str(e.get("character") or "").strip()
            language = str(e.get("language") or "").strip()
            model_dir = str(e.get("modelDir") or "").strip()
            ref_audio = str(e.get("refAudioPath") or "").strip()
            ref_text = str(e.get("refAudioText") or "").strip()
            if not (character and language and model_dir and ref_audio and ref_text):
                raise ValueError("load 参数不完整：character / language / modelDir / refAudioPath / refAudioText 都需要")
            t1 = time.time()
            prev = current
            if current:

                _unload(current)
                current = None
            try:
                genie.load_character(character_name=character, onnx_model_dir=model_dir, language=language)
                genie.set_reference_audio(character_name=character, audio_path=ref_audio, audio_text=ref_text, language=language)
            except Exception:

                if prev and prev == character:
                    current = None
                raise
            current = character
            return {"character": character, "language": language, "replaced": prev, "ms": int((time.time() - t1) * 1000)}

        if cmd == "unload":
            t1 = time.time()
            prev = current
            if current:
                _unload(current)
                current = None
            else:
                gc.collect()
            return {"unloaded": prev, "ms": int((time.time() - t1) * 1000)}

        if cmd == "tts":
            if not current:
                raise RuntimeError("TTS 模型未加载：请先「启动TTS」")
            text = str(req.get("text") or "").strip()
            out = str(req.get("out") or "").strip()
            if not text:
                raise ValueError("tts 文本为空")
            if not out:
                raise ValueError("tts 缺少 out 路径")
            parent = os.path.dirname(out)
            if parent:
                os.makedirs(parent, exist_ok=True)

            try:
                if os.path.exists(out):
                    os.remove(out)
            except Exception:
                pass
            t1 = time.time()
            genie.tts(character_name=current, text=text, play=False, split_sentence=False, save_path=out)
            if (not os.path.exists(out)) or os.path.getsize(out) <= 44:
                raise RuntimeError("genie.tts 没有产出有效音频（检查参考音频/模型或看 stderr 日志）")
            return {"path": out, "bytes": os.path.getsize(out), "ms": int((time.time() - t1) * 1000)}

        raise ValueError(f"未知命令：{cmd}")

    for raw in sys.stdin:
        line = raw.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception as e:  # noqa: BLE001
            emit({"event": "protocol_error", "error": str(e)})
            continue
        rid = req.get("id")
        try:
            result = handle(req)
            emit({"id": rid, "ok": True, "result": result})
            if req.get("cmd") == "shutdown":
                break
        except Exception as e:  # noqa: BLE001
            print(traceback.format_exc(limit=4), file=sys.stderr, flush=True)
            emit({"id": rid, "ok": False, "error": str(e) or e.__class__.__name__})


    if current:
        _safe("shutdown-unload", lambda: _unload(current))


if __name__ == "__main__":
    main()
