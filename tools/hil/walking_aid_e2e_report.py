#!/usr/bin/env python3
"""Report for WalkingAidSessionE2eTest timelines (build/hil/results/walking-aid-e2e/<session>.jsonl).

  walking_aid_e2e_report.py <result_dir> <clips_dir>

Writes <result_dir>/report.md: per session, what Walking Aid said and when (seconds of clip time, aligned on the first
analyzed frame), the clip's scene marks, pace statistics (utterances per minute, words per minute while speaking,
pauses between utterances, time from an object's first detection to its description) and the mid-session questions.
With ffmpeg and a Piper voice (WALKING_AID_E2E_PIPER_VOICE, default the en_US-amy-medium voice used for fixtures), it
also renders <session>_review.mp4: the clip with Walking Aid's and the assistant's speech as subtitles and as
synthesized audio at the moments they were spoken, so a person can watch and listen to the session's pace.
Standard library only; run with python3 -I.
"""
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
from pathlib import Path

result_dir, clips_dir = Path(sys.argv[1]), Path(sys.argv[2])
voice = Path(os.environ.get("WALKING_AID_E2E_PIPER_VOICE",
                            Path.home() / "nvme_tmp/glasses_q_fixtures/dl_piper_voices/en_US-amy-medium.onnx"))


def load(path):
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def text_of(e):
    return e["detail"].split("text=", 1)[1] if "text=" in e["detail"] else e["detail"]


def kind_of(e):
    m = re.search(r"kind=(\S+)", e["detail"])
    return m.group(1) if m else "?"


def utter_id(e):
    m = re.search(r"id=(\S+)", e["detail"])
    return m.group(1) if m else None


def srt_time(seconds):
    ms = max(0, int(round(seconds * 1000)))
    return f"{ms // 3600000:02d}:{ms // 60000 % 60:02d}:{ms // 1000 % 60:02d},{ms % 1000:03d}"


out = ["# Walking Aid end-to-end sessions", ""]
for jsonl in sorted(result_dir.glob("*.jsonl")):
    name = jsonl.stem
    events = load(jsonl)
    frames = [e for e in events if e["source"] == "wa" and e["name"] == "frame"]
    if not frames:
        out += [f"## {name}", "", "No analyzed frames.", ""]
        continue
    t0 = frames[0]["t"]
    clock = lambda e: (e["t"] - t0) / 1000.0
    meta_path = clips_dir / f"session_{name}.json"
    marks = json.loads(meta_path.read_text())["marks"] if meta_path.exists() else []
    spoken = [e for e in events if e["source"] == "wa" and e["name"] == "speak"]
    done = {utter_id(e): e for e in events if e["source"] == "wa" and e["name"] == "speak_done"}
    assistant = [e for e in events if e["source"] == "q" and e["name"] == "speak"]
    questions = [e for e in events if e["source"] == "test" and e["name"] == "question"]

    detect_ms = statistics.median(int(re.search(r"ms=(\d+)", f["detail"]).group(1)) for f in frames)
    detector = next((e["detail"] for e in events if e["source"] == "test" and e["name"] == "detector"), "") or "unknown"
    out += [f"## Session `{name}`", "", f"Detector: {detector}. Frames analyzed: {len(frames)} "
            f"({len(frames) / max(1e-3, (frames[-1]['t'] - t0) / 1000):.1f} per second); "
            f"median detection time {detect_ms} ms.", ""]
    out += ["| clip time | who | what |", "|---:|---|---|"]
    rows = [(m["t"], "scene", m["label"] + (f" ({m.get('sign') or m.get('plate') or ''})" if m.get("sign") or m.get("plate") else ""))
            for m in marks]
    rows += [(clock(e), f"Walking Aid ({kind_of(e)})", text_of(e)) for e in spoken]
    rows += [(clock(e), "assistant", text_of(e)) for e in assistant]
    rows += [(clock(e), "question", e["detail"]) for e in questions]
    rows += [(clock(e), "goal", e["detail"]) for e in events if e["source"] == "wa" and e["name"] in ("goal", "goal_blocked")]
    rows += [(clock(e), "held", text_of(e)) for e in events if e["source"] == "wa" and e["name"] == "hold"]
    for t, who, what in sorted(rows, key=lambda r: r[0]):
        out.append(f"| {t:6.1f} s | {who} | {what.replace('|', '/')} |")
    out.append("")

    explore = [e for e in spoken if kind_of(e) == "explore"]
    pauses, talk_s, words = [], 0.0, 0
    for a, b in zip(explore, explore[1:]):
        end = done.get(utter_id(a))
        if end and "outcome=DONE" in end["detail"]:
            pauses.append((b["t"] - end["t"]) / 1000)
    for e in spoken:
        end = done.get(utter_id(e))
        if end and "outcome=DONE" in end["detail"]:
            talk_s += (end["t"] - e["t"]) / 1000
            words += len(text_of(e).split())
    span_min = max(1e-3, (events[-1]["t"] - t0) / 60000)
    # Detection-to-speech latency: first frame showing the described label, until its description starts.
    latencies = []
    for e in explore:
        label = text_of(e).lower()
        first = next((f for f in frames if f["t"] <= e["t"] and any(
            obj.split("@")[0] in label or obj.split("@")[0].replace("person", "people") in label
            for obj in re.sub(r".*objs=", "", f["detail"]).split(",") if obj)), None)
        if first:
            latencies.append((e["t"] - first["t"]) / 1000)
    out += ["**Pace**", "",
            f"- Explore descriptions: {len(explore)} ({len(explore) / span_min:.1f} per minute); all speech "
            f"{len(spoken)} utterances, {words} words in {talk_s:.1f} s of talking "
            f"({(words / talk_s * 60) if talk_s else 0:.0f} words per minute while speaking, "
            f"{100 * talk_s / (span_min * 60):.0f} % of the session).",
            f"- Pauses between descriptions: " + (f"median {statistics.median(pauses):.1f} s, min {min(pauses):.1f} s, "
                                                  f"max {max(pauses):.1f} s" if pauses else "n/a") + ".",
            f"- From first detection to description: " + (f"median {statistics.median(latencies):.1f} s, max {max(latencies):.1f} s"
                                                          if latencies else "n/a") + ".",
            ""]
    if questions:
        out += ["**Questions**", ""] + [f"- {q['detail']}" for q in questions] + [""]

    # --- Review video ----------------------------------------------------------------------------------------------
    clip = clips_dir / f"session_{name}.mp4"
    if not (clip.exists() and shutil.which("ffmpeg")):
        continue
    with tempfile.TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        lines = sorted([(clock(e), f"Walking Aid: {text_of(e)}", e) for e in spoken] +
                       [(clock(e), f"Assistant: {text_of(e)}", e) for e in assistant] +
                       [(clock(e), "[" + re.sub(r" text=.*", "", e["detail"]) + "]", None) for e in questions],
                       key=lambda r: r[0])
        srt = []
        for i, (t, label, e) in enumerate(lines):
            end = done.get(utter_id(e)) if e is not None else None
            stop = clock(end) if end else t + 2.5
            srt.append(f"{i + 1}\n{srt_time(t)} --> {srt_time(max(stop, t + 1.0))}\n{label}\n")
        (tmp / "subs.srt").write_text("\n".join(srt))
        inputs, filters, mix = ["-i", str(clip)], [], []
        piper = shutil.which("piper")
        if piper and voice.exists():
            n = 0
            for t, label, e in lines:
                if e is None or t < 0:
                    continue
                wav = tmp / f"u{n}.wav"
                subprocess.run([piper, "-m", str(voice), "-f", str(wav)], input=text_of(e).encode(),
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if wav.exists():
                    inputs += ["-i", str(wav)]
                    ms = int(t * 1000)
                    filters.append(f"[{n + 1}:a]adelay={ms}|{ms}[a{n}]")
                    mix.append(f"[a{n}]")
                    n += 1
        review = result_dir / f"{name}_review.mp4"
        vf = f"subtitles={tmp / 'subs.srt'}:force_style='Fontsize=13,MarginV=18'"
        cmd = ["ffmpeg", "-loglevel", "error", "-y"] + inputs
        if mix:
            fc = ";".join(filters + [f"{''.join(mix)}amix=inputs={len(mix)}:normalize=0[aout]", f"[0:v]{vf}[vout]"])
            cmd += ["-filter_complex", fc, "-map", "[vout]", "-map", "[aout]", "-c:a", "aac"]
        else:
            cmd += ["-vf", vf]
        cmd += ["-c:v", "libx264", "-crf", "23", "-pix_fmt", "yuv420p", "-movflags", "+faststart", str(review)]
        if subprocess.run(cmd).returncode == 0:
            out += [f"Review video: `{review.name}`", ""]

(result_dir / "report.md").write_text("\n".join(out))
print(result_dir / "report.md")
