#!/usr/bin/env python3
"""Render a phone-size preview of the v1.6 main screen (bg + cards)."""
import os
from PIL import Image, ImageDraw, ImageFont

HERE = os.path.dirname(__file__)
BG = os.path.join(HERE, "..", "app", "src", "main", "res", "drawable-nodpi", "bg_main.jpg")
OUT = os.path.expanduser("~/workspace/your_files/rottr-importer-v16-preview.png")
W, H = 1080, 2400
SANS = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
BOLD = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"


def font(size, bold=False):
    return ImageFont.truetype(BOLD if bold else SANS, size)


img = Image.open(BG).convert("RGBA").resize((W, H))
overlay = Image.new("RGBA", (W, H), (11, 20, 26, 150))
img = Image.alpha_composite(img, overlay)
d = ImageDraw.Draw(img, "RGBA")
TEXT, MUTED, ACCENT = (234, 244, 248), (157, 184, 196), (127, 200, 219)
CARD, STROKE = (20, 36, 46, 238), (36, 64, 79)
x0, x1 = 48, W - 48


def card(y, h):
    d.rounded_rectangle([x0, y, x1, y + h], 54, fill=CARD, outline=STROKE, width=3)
    return y + 42


def button(y, text, primary=False):
    h = 150 if primary else 140
    if primary:
        for i in range(x1 - x0 - 96):
            t = i / (x1 - x0 - 96)
            c = tuple(int(a + (b - a) * t) for a, b in zip((46, 125, 140), (127, 200, 219)))
            d.line([(x0 + 48 + i, y), (x0 + 48 + i, y + h)], fill=c)
        d.rounded_rectangle([x0 + 48, y, x1 - 48, y + h], 42, outline=(127, 200, 219), width=2)
        col, f = (6, 34, 43), font(48, True)
    else:
        d.rounded_rectangle([x0 + 48, y, x1 - 48, y + h], 42, fill=(26, 48, 61), outline=STROKE, width=3)
        col, f = TEXT, font(44)
    tw = d.textlength(text, font=f)
    d.text(((W - tw) / 2, y + h / 2 - 30), text, font=f, fill=col)
    return y + h + 24


def chip(y, text, ready=True):
    f = font(38)
    tw = d.textlength(text, font=f)
    d.rounded_rectangle([x0 + 48, y, x0 + 48 + tw + 66, y + 84], 42,
                        fill=(14, 27, 36), outline=STROKE, width=3)
    d.text((x0 + 81, y + 18), text, font=f, fill=ACCENT if ready else MUTED)
    return y + 108


d.text((x0, 64), "ROTTR Mod Importer", font=font(74, True), fill=TEXT)
d.text((x0, 162), "Instale mods do Rise of the Tomb Raider", font=font(40), fill=MUTED)
d.text((x0, 214), "direto na pasta do jogo.", font=font(40), fill=MUTED)

y = card(320, 640)
d.text((x0 + 48, y), "1 · Pasta do jogo", font=font(44, True), fill=ACCENT)
y = chip(y + 66, "Pasta pronta")
d.text((x0 + 48, y), "Pasta selecionada: game", font=font(40), fill=MUTED)
y = button(y + 76, "Escolher pasta do jogo", primary=True)
y = button(y, "Outra pasta…")

y = card(1010, 990)
d.text((x0 + 48, y), "2 · Arquivos de mod", font=font(44, True), fill=ACCENT)
y = chip(y + 66, "Mods prontos")
for line in ["3 mod(s) na fila:", "1. Bunny Lara Barefoot.zip",
             "2. Lara Nude Jiggle (Barefoot).7z", "3. outfit-siberia.zip"]:
    d.text((x0 + 48, y), line, font=font(40), fill=MUTED)
    y += 56
y = button(y + 16, "Escolher arquivos de mod")
d.text((x0 + 48, y + 8), "3 · Instalar", font=font(44, True), fill=ACCENT)
y = button(y + 84, "Instalar mods", primary=True)
d.text((x0 + 48, y + 4), "Mod 2 de 3: Lara Nude Jiggle (Barefoot).7z", font=font(38), fill=ACCENT)
d.text((x0 + 48, y + 58), "Gerando pacote… 64%", font=font(38), fill=ACCENT)
d.rounded_rectangle([x0 + 48, y + 128, x1 - 48, y + 156], 14, fill=(14, 27, 36))
d.rounded_rectangle([x0 + 48, y + 128, x0 + 48 + int((x1 - x0 - 96) * 0.64), y + 156], 14,
                    fill=(127, 200, 219))

y = card(2030, 300)
d.text((x0 + 48, y), "Mods instalados", font=font(44, True), fill=ACCENT)
d.text((x0 + 48, y + 80), "bunny_lara_barefoot", font=font(42), fill=TEXT)
d.text((x1 - 260, y + 80), "Remover", font=font(40), fill=(232, 160, 160))

img.convert("RGB").save(OUT)
print(OUT)
