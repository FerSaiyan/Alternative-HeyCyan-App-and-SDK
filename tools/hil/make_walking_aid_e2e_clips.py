#!/usr/bin/env python3
"""Builds the Walking Aid end-to-end session clips (640x480, 15 fps H.264) from real photos.

session_bus.mp4  (60 s): head-turn pan over a street panorama (people -> cars -> back to people),
                 then a distractor bus (545 TRABALHADOR) approaching, then the target bus (216 CABRAL).
session_ride.mp4 (50 s): lead-in street scene, a wrong car (JPQ9870) approaching, then the ride car
                 (silver Renault Duster, AYO9034) approaching.

Usage: make_walking_aid_e2e_clips.py <src_dir> <out_dir>
(src_dir holds the source photos named as below; out_dir gets the clips plus a .json timeline each)
Sources (see SOURCES.md written next to the clips): Roboflow letreiro set (CC BY 4.0), OpenALPR benchmarks
endtoend/br (AGPL-3.0 repository), Ultralytics assets zidane.jpg / bus.jpg (AGPL-3.0).
"""
import json
import random
import subprocess
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageFilter

W, H, FPS = 640, 480, 15
rng = random.Random(1234)
nrng = np.random.default_rng(1234)

src = Path(sys.argv[1])
out = Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)


def load(name):
    return Image.open(src / name).convert("RGB")


def fit_height(img, h):
    return img.resize((round(img.width * h / img.height), h), Image.LANCZOS)


def cover(img, w=W, h=H):
    s = max(w / img.width, h / img.height)
    r = img.resize((round(img.width * s), round(img.height * s)), Image.LANCZOS)
    x, y = (r.width - w) // 2, (r.height - h) // 2
    return r.crop((x, y, x + w, y + h))


def background():
    top = np.linspace([150, 180, 210], [185, 190, 195], H // 2)
    bottom = np.linspace([95, 95, 98], [70, 70, 72], H - H // 2)
    grad = np.concatenate([top, bottom])[:, None, :].repeat(W, axis=1)
    return Image.fromarray(grad.astype(np.uint8))


BG = background()


def camera(frame, t):
    """Glasses-like camera: walking bob, hand-held jitter, sensor noise."""
    dx = rng.uniform(-2, 2)
    dy = 4 * np.sin(2 * np.pi * 1.8 * t) + rng.uniform(-2, 2)
    f = frame.transform(frame.size, Image.AFFINE, (1, 0, dx, 0, 1, dy), resample=Image.BILINEAR,
                        fillcolor=(80, 80, 80))
    a = np.asarray(f).astype(np.int16) + nrng.normal(0, 3, (H, W, 3)).astype(np.int16)
    return Image.fromarray(np.clip(a, 0, 255).astype(np.uint8))


def approach(img, scale, focus=(0.5, 0.5)):
    """The photo at [scale] of its frame-covering size, on a neutral street background (scale<1 = far away)."""
    full = cover(img, round(W * 1.0), round(H * 1.0))
    if scale >= 1:
        return full
    small = full.resize((round(W * scale), round(H * scale)), Image.LANCZOS)
    canvas = BG.copy()
    x = round((W - small.width) * focus[0])
    y = round((H - small.height) * 0.62)
    canvas.paste(small, (x, y))
    return canvas


def ease(u):
    u = min(max(u, 0.0), 1.0)
    return u * u * (3 - 2 * u)


class Clip:
    def __init__(self, name):
        self.name = name
        self.frames = []
        self.marks = []

    def mark(self, label, **extra):
        self.marks.append({"t": round(len(self.frames) / FPS, 2), "label": label, **extra})

    def add(self, seconds, render):
        n = round(seconds * FPS)
        for i in range(n):
            t = len(self.frames) / FPS
            self.frames.append(camera(render(i / max(1, n - 1)), t))

    def write(self):
        path = out / f"{self.name}.mp4"
        cmd = ["ffmpeg", "-loglevel", "error", "-y", "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{W}x{H}",
               "-r", str(FPS), "-i", "-", "-c:v", "libx264", "-preset", "slow", "-crf", "20", "-g", str(FPS),
               "-pix_fmt", "yuv420p", "-movflags", "+faststart", "-map_metadata", "-1", "-bitexact", str(path)]
        p = subprocess.Popen(cmd, stdin=subprocess.PIPE)
        for f in self.frames:
            p.stdin.write(f.tobytes())
        p.stdin.close()
        assert p.wait() == 0
        (out / f"{self.name}.json").write_text(json.dumps(
            {"clip": path.name, "fps": FPS, "width": W, "height": H,
             "duration_s": round(len(self.frames) / FPS, 2), "marks": self.marks}, indent=1))
        print(path, len(self.frames) / FPS, "s")


# --- Session 1: explore pan, then buses ---------------------------------------------------------
pano = [fit_height(load("zidane.jpg"), H), fit_height(load("HPM9362.jpg"), H), fit_height(load("AYO9034.jpg"), H)]
strip = Image.new("RGB", (sum(p.width for p in pano), H))
x = 0
for p in pano:
    strip.paste(p, (x, 0))
    x += p.width
start_x, end_x = (pano[0].width - W) // 2, strip.width - W


def pan(a, b):
    return lambda u: strip.crop((round(a + (b - a) * ease(u)), 0, round(a + (b - a) * ease(u)) + W, H))


bus = Clip("session_bus")
bus.mark("people_ahead", objects=["person", "person"])
bus.add(5, pan(start_x, start_x))
bus.mark("head_turn_right")
bus.add(7, pan(start_x, end_x))
bus.mark("cars_ahead", objects=["car"])
bus.add(4, pan(end_x, end_x))
bus.mark("head_turn_back_left")
bus.add(5, pan(end_x, start_x))
bus.mark("people_again")
bus.add(3, pan(start_x, start_x))
trab = load("IMG557_TRABALHADOR_jpg.rf.2747a651d3a7bbf31f3f39a83011a5b5.jpg")
cabral = load("IMG158_CABRALPORTAO_jpg.rf.e0531ad0fa1bca9b29c5f3e82336358b.jpg")
bus.mark("bus_far", sign="545 TRABALHADOR", plate="BDX6E80", fleet="PI006")
bus.add(8, lambda u: approach(trab, 0.45 + 0.55 * ease(u), focus=(0.35, 0.5)))
bus.mark("bus_close", sign="545 TRABALHADOR")
bus.add(6, lambda u: approach(trab, 1.0))
bus.mark("bus_far", sign="216 CABRAL", plate="AUN9H74", fleet="CA001")
bus.add(8, lambda u: approach(cabral, 0.45 + 0.55 * ease(u), focus=(0.6, 0.5)))
bus.mark("bus_close", sign="216 CABRAL")
bus.add(14, lambda u: approach(cabral, 1.0))
bus.mark("end")
bus.write()

# --- Session 2: ride ----------------------------------------------------------------------------
street = load("bus.jpg")
wrong = load("JPQ9870.jpg")
ride_car = load("AYO9034.jpg")
ride = Clip("session_ride")
ride.mark("street")
ride.add(22, lambda u: cover(street).crop((0, 0, W, H)))
ride.mark("car_far", plate="JPQ9870", color="black", model="Ford Ka", expected="no match")
ride.add(7, lambda u: approach(wrong, 0.5 + 0.5 * ease(u)))
ride.add(5, lambda u: approach(wrong, 1.0))
ride.mark("car_far", plate="AYO9034", color="silver", model="Renault Duster", expected="match")
ride.add(8, lambda u: approach(ride_car, 0.5 + 0.5 * ease(u)))
ride.mark("car_close", plate="AYO9034")
ride.add(10, lambda u: approach(ride_car, 1.0))
ride.mark("end")
ride.write()
